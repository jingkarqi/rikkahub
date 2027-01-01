package me.rerere.rikkahub.data.files

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.datastore.DisplaySetting
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.db.dao.ManagedFileDAO
import me.rerere.rikkahub.data.db.entity.ManagedFileEntity
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Avatar
import me.rerere.rikkahub.data.repository.FilesRepository
import me.rerere.rikkahub.data.sync.BackupManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import kotlin.uuid.Uuid

class PersistentAssetFilesTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val filesDir: File
        get() = File(temp.root, "files").apply { mkdirs() }

    private fun createFile(relativePath: String, content: String = "img-bytes"): File {
        val file = File(filesDir, relativePath)
        file.parentFile!!.mkdirs()
        file.writeText(content)
        return file
    }

    private fun openTestSettingsStore(name: String = "settings.preferences_pb"): Pair<SettingsStore, CoroutineScope> {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val dataStore = PreferenceDataStoreFactory.create(
            scope = scope,
            produceFile = { File(temp.root, name) },
        )
        return SettingsStore(dataStore, scope) to scope
    }

    @Test
    fun `migrates legacy upload avatars and backgrounds and keeps chat upload files intact`() {
        val assistantAvatarFile = createFile("upload/assistant-avatar.jpg", "assistant-avatar")
        val userAvatarFile = createFile("upload/user-avatar.png", "user-avatar")
        val bgFile = createFile("upload/bg.webp", "bg-content")
        val chatAttachmentFile = createFile("upload/chat-photo.jpg", "chat-photo")

        val assistant = Assistant(
            id = Uuid.random(),
            name = "Alice",
            avatar = Avatar.Image(PersistentAssetFiles.toFileUriString(assistantAvatarFile)),
            background = PersistentAssetFiles.toFileUriString(bgFile),
        )
        val initial = Settings(
            displaySetting = DisplaySetting(
                userAvatar = Avatar.Image(PersistentAssetFiles.toFileUriString(userAvatarFile)),
            ),
            assistants = listOf(assistant),
        )

        val plan = PersistentAssetFiles.prepareMigration(filesDir, initial)
        assertFalse(plan.isEmpty)

        val migrated = PersistentAssetFiles.applyMigration(initial, plan)
        val removedUploadPaths = PersistentAssetFiles.cleanupMigratedUploadFiles(filesDir, plan, migrated)

        val expectedAssistantAvatar = File(filesDir, "avatars/assistant-avatar.jpg")
        val expectedUserAvatar = File(filesDir, "avatars/user-avatar.png")
        val expectedBg = File(filesDir, "backgrounds/bg.webp")

        assertTrue(expectedAssistantAvatar.isFile)
        assertEquals("assistant-avatar", expectedAssistantAvatar.readText())
        assertTrue(expectedUserAvatar.isFile)
        assertEquals("user-avatar", expectedUserAvatar.readText())
        assertTrue(expectedBg.isFile)
        assertEquals("bg-content", expectedBg.readText())

        assertEquals(
            Avatar.Image(PersistentAssetFiles.toFileUriString(expectedAssistantAvatar)),
            migrated.assistants.single().avatar,
        )
        assertEquals(
            PersistentAssetFiles.toFileUriString(expectedBg),
            migrated.assistants.single().background,
        )
        assertEquals(
            Avatar.Image(PersistentAssetFiles.toFileUriString(expectedUserAvatar)),
            migrated.displaySetting.userAvatar,
        )
        // URI 必须保持 file:/// 前缀，以兼容 Android 与 web-ui 的 resolveFileUrl
        assertTrue((migrated.assistants.single().avatar as Avatar.Image).url.startsWith("file:///"))

        // 旧 upload/ 副本已清理，且普通聊天附件不受影响
        assertFalse(assistantAvatarFile.exists())
        assertFalse(userAvatarFile.exists())
        assertFalse(bgFile.exists())
        assertTrue(chatAttachmentFile.isFile)
        assertEquals(
            setOf("upload/assistant-avatar.jpg", "upload/user-avatar.png", "upload/bg.webp"),
            removedUploadPaths,
        )

        // 幂等性：再次执行迁移为空计划
        val secondPlan = PersistentAssetFiles.prepareMigration(filesDir, migrated)
        assertTrue(secondPlan.isEmpty)
    }

    @Test
    fun `migration handles shared upload file across avatar and background without data loss`() {
        val sharedFile = createFile("upload/shared.png", "shared-image")
        val sharedUri = PersistentAssetFiles.toFileUriString(sharedFile)

        val assistantA = Assistant(id = Uuid.random(), avatar = Avatar.Image(sharedUri))
        val assistantB = Assistant(id = Uuid.random(), avatar = Avatar.Image(sharedUri), background = sharedUri)
        val initial = Settings(assistants = listOf(assistantA, assistantB))

        val plan = PersistentAssetFiles.prepareMigration(filesDir, initial)
        val migrated = PersistentAssetFiles.applyMigration(initial, plan)
        val removed = PersistentAssetFiles.cleanupMigratedUploadFiles(filesDir, plan, migrated)

        val expectedAvatar = File(filesDir, "avatars/shared.png")
        val expectedBg = File(filesDir, "backgrounds/shared.png")
        assertTrue(expectedAvatar.isFile)
        assertTrue(expectedBg.isFile)
        assertEquals(Avatar.Image(PersistentAssetFiles.toFileUriString(expectedAvatar)), migrated.assistants[0].avatar)
        assertEquals(Avatar.Image(PersistentAssetFiles.toFileUriString(expectedAvatar)), migrated.assistants[1].avatar)
        assertEquals(PersistentAssetFiles.toFileUriString(expectedBg), migrated.assistants[1].background)
        assertFalse(sharedFile.exists())
        assertEquals(setOf("upload/shared.png"), removed)
    }

    @Test
    fun `partial migration failure keeps legacy upload file intact when background target cannot be created`() {
        val sharedFile = createFile("upload/shared.png", "shared-image")
        val sharedUri = PersistentAssetFiles.toFileUriString(sharedFile)
        // 占坑制造 backgrounds 目录创建失败
        File(filesDir, FileFolders.BACKGROUNDS).writeText("not-a-directory")

        val assistant = Assistant(
            id = Uuid.random(),
            avatar = Avatar.Image(sharedUri),
            background = sharedUri,
        )
        val initial = Settings(assistants = listOf(assistant))

        val plan = PersistentAssetFiles.prepareMigration(filesDir, initial)
        val migrated = PersistentAssetFiles.applyMigration(initial, plan)
        val removed = PersistentAssetFiles.cleanupMigratedUploadFiles(filesDir, plan, migrated)

        // 头像迁移成功，背景迁移失败保持原 URI，因此原 upload/shared.png 仍被背景引用，绝不能删
        assertTrue(File(filesDir, "avatars/shared.png").isFile)
        assertEquals(
            Avatar.Image(PersistentAssetFiles.toFileUriString(File(filesDir, "avatars/shared.png"))),
            migrated.assistants.single().avatar,
        )
        assertEquals(sharedUri, migrated.assistants.single().background)
        assertTrue(sharedFile.isFile)
        assertTrue(removed.isEmpty())
    }

    @Test
    fun `applyMigration does not overwrite concurrent user edit to assistant avatar`() {
        val oldUploadFile = createFile("upload/old.jpg", "old")
        val brandNewAvatarFile = createFile("avatars/new.jpg", "new")
        val assistantId = Uuid.random()

        val beforeEdit = Settings(
            assistants = listOf(
                Assistant(id = assistantId, avatar = Avatar.Image(PersistentAssetFiles.toFileUriString(oldUploadFile)))
            )
        )
        val plan = PersistentAssetFiles.prepareMigration(filesDir, beforeEdit)

        // 模拟迁移复制阶段期间，用户把助手头像改成了新图片
        val concurrentSettings = Settings(
            assistants = listOf(
                Assistant(
                    id = assistantId,
                    avatar = Avatar.Image(PersistentAssetFiles.toFileUriString(brandNewAvatarFile)),
                )
            )
        )
        val applied = PersistentAssetFiles.applyMigration(concurrentSettings, plan)

        assertEquals(
            Avatar.Image(PersistentAssetFiles.toFileUriString(brandNewAvatarFile)),
            applied.assistants.single().avatar,
        )
    }

    @Test
    fun `migration rewrites cross-package restored backup file prefixes`() {
        val restoredUpload = createFile("upload/from-old-device.jpg", "old-device")
        val restoredAvatar = createFile("avatars/already-avatar.png", "already-avatar")

        val initial = Settings(
            displaySetting = DisplaySetting(
                userAvatar = Avatar.Image("file:///data/user/0/other.pkg/files/avatars/already-avatar.png"),
            ),
            assistants = listOf(
                Assistant(
                    id = Uuid.random(),
                    avatar = Avatar.Image("file:///data/user/0/other.pkg/files/upload/from-old-device.jpg"),
                )
            ),
        )

        val plan = PersistentAssetFiles.prepareMigration(filesDir, initial)
        val migrated = PersistentAssetFiles.applyMigration(initial, plan)
        PersistentAssetFiles.cleanupMigratedUploadFiles(filesDir, plan, migrated)

        val expectedMigrated = File(filesDir, "avatars/from-old-device.jpg")
        assertTrue(expectedMigrated.isFile)
        assertFalse(restoredUpload.exists())
        assertTrue(restoredAvatar.isFile)
        assertEquals(
            Avatar.Image(PersistentAssetFiles.toFileUriString(expectedMigrated)),
            migrated.assistants.single().avatar,
        )
        assertEquals(
            Avatar.Image(PersistentAssetFiles.toFileUriString(restoredAvatar)),
            migrated.displaySetting.userAvatar,
        )
    }

    @Test
    fun `handles unicode, spaces, special characters, case-insensitive schemes, and rejects remote authorities`() {
        val spaceFile = createFile("avatars/my avatar #1%.jpg", "space")
        val chineseFile = createFile("avatars/头像.png", "chinese")

        val encodedSpaceUri = PersistentAssetFiles.toFileUriString(spaceFile)
        val encodedChineseUri = PersistentAssetFiles.toFileUriString(chineseFile)

        // 统一 ASCII 百分号编码（与 Android Uri.fromFile 对齐）
        assertTrue(encodedSpaceUri.startsWith("file:///"))
        assertTrue(encodedSpaceUri.contains("my%20avatar%20%231%25.jpg"))
        assertTrue(encodedChineseUri.contains("%E5%A4%B4%E5%83%8F.png"))

        assertEquals(
            "avatars/my avatar #1%.jpg",
            PersistentAssetFiles.resolveLocalAssetRelativePath(filesDir, encodedSpaceUri)
        )
        assertEquals("avatars/头像.png", PersistentAssetFiles.resolveLocalAssetRelativePath(filesDir, encodedChineseUri))
        // 未编码的空格、单斜杠、大写 scheme、带 query 参数均能正确解析
        assertEquals(
            "avatars/my avatar #1%.jpg",
            PersistentAssetFiles.resolveLocalAssetRelativePath(filesDir, "FILE://${spaceFile.absolutePath}"),
        )
        assertEquals(
            "avatars/头像.png",
            PersistentAssetFiles.resolveLocalAssetRelativePath(filesDir, "file:${chineseFile.absolutePath}?v=1"),
        )
        // 远端 authority 与路径穿越、多级子路径均必须拒绝
        assertNull(
            PersistentAssetFiles.resolveLocalAssetRelativePath(
                filesDir,
                "file://remote-host${chineseFile.absolutePath}",
            )
        )
        assertNull(
            PersistentAssetFiles.resolveLocalAssetRelativePath(
                filesDir,
                "file://${filesDir.absolutePath}/avatars/../../outside.jpg",
            )
        )
        assertNull(
            PersistentAssetFiles.resolveLocalAssetRelativePath(
                filesDir,
                "file://${filesDir.absolutePath}/avatars/sub/a.jpg",
            )
        )

        // 幂等性：已编码的中文头像再次迁移时不应触发冗余重写
        val alreadyMigrated = Settings(displaySetting = DisplaySetting(userAvatar = Avatar.Image(encodedChineseUri)))
        assertTrue(PersistentAssetFiles.prepareMigration(filesDir, alreadyMigrated).isEmpty)
    }

    @Test
    fun `rejects symlinked avatars directory and external symlinks inside upload`() {
        val outsideDir = temp.newFolder("outside")
        val outsideFile = File(outsideDir, "secret.jpg").apply { writeText("secret") }
        val symlinkInUpload = File(filesDir, "upload/evil.jpg").apply { parentFile!!.mkdirs() }
        Files.createSymbolicLink(symlinkInUpload.toPath(), outsideFile.toPath())

        val symlinkAvatarsDir = File(filesDir, FileFolders.AVATARS)
        Files.createSymbolicLink(symlinkAvatarsDir.toPath(), outsideDir.toPath())

        val legitUpload = createFile("upload/legit.jpg", "legit")
        val settings = Settings(
            displaySetting = DisplaySetting(
                userAvatar = Avatar.Image("file://${symlinkInUpload.absolutePath}"),
            ),
            assistants = listOf(
                Assistant(
                    id = Uuid.random(),
                    avatar = Avatar.Image(PersistentAssetFiles.toFileUriString(legitUpload)),
                )
            ),
        )

        val plan = PersistentAssetFiles.prepareMigration(filesDir, settings)
        assertTrue(plan.isEmpty)
        assertTrue(outsideFile.isFile)
        assertTrue(legitUpload.isFile)
    }

    @Test
    fun `cleanupMigratedUploadFiles unlinks broken symlink without following target`() {
        val missingTarget = File(temp.root, "nonexistent.jpg")
        val brokenLink = File(filesDir, "upload/broken.jpg").apply { parentFile!!.mkdirs() }
        Files.createSymbolicLink(brokenLink.toPath(), missingTarget.toPath())

        val plan = PersistentAssetFiles.MigrationPlan(
            uriReplacements = mapOf(("file://${brokenLink.absolutePath}" to FileFolders.AVATARS) to "file:///dummy"),
            migratedUploadPaths = setOf("upload/broken.jpg"),
        )
        val removed = PersistentAssetFiles.cleanupMigratedUploadFiles(filesDir, plan, Settings())
        assertEquals(setOf("upload/broken.jpg"), removed)
        assertFalse(Files.exists(brokenLink.toPath(), LinkOption.NOFOLLOW_LINKS))
    }

    @Test
    fun `migration ignores remote urls, emoji, missing files, and files outside filesDir`() {
        val externalFile = temp.newFile("external.jpg").apply { writeText("external") }
        val externalUri = PersistentAssetFiles.toFileUriString(externalFile)
        val missingUri = PersistentAssetFiles.toFileUriString(File(filesDir, "upload/missing.jpg"))

        val initial = Settings(
            displaySetting = DisplaySetting(userAvatar = Avatar.Emoji("🐱")),
            assistants = listOf(
                Assistant(
                    id = Uuid.random(),
                    avatar = Avatar.Image("https://example.com/avatar.png"),
                    background = externalUri,
                ),
                Assistant(
                    id = Uuid.random(),
                    avatar = Avatar.Image(missingUri),
                    background = "content://media/external/images/1",
                ),
            ),
        )

        val plan = PersistentAssetFiles.prepareMigration(filesDir, initial)
        assertTrue(plan.isEmpty)
        assertTrue(externalFile.isFile)
    }

    @Test
    fun `deleteUnreferenced preserves shared files between user and assistants until last reference is gone`() {
        val sharedAvatar = createFile("avatars/shared.jpg", "shared")
        val sharedBg = createFile("backgrounds/shared.png", "bg")
        val oldAvatar = createFile("avatars/old.jpg", "old")
        val externalFile = temp.newFile("outside.png").apply { writeText("outside") }

        val sharedAvatarUri = PersistentAssetFiles.toFileUriString(sharedAvatar)
        val sharedBgUri = PersistentAssetFiles.toFileUriString(sharedBg)
        val oldAvatarUri = PersistentAssetFiles.toFileUriString(oldAvatar)

        val settingsUserStillHoldsAvatar = Settings(
            displaySetting = DisplaySetting(userAvatar = Avatar.Image(sharedAvatarUri)),
            assistants = listOf(
                Assistant(id = Uuid.random(), avatar = Avatar.Dummy, background = sharedBgUri),
            ),
        )

        // 批量删除：oldAvatar 无引用被删，sharedAvatar 仍被 userAvatar 引用保留，sharedBg 仍被助手引用保留
        val deleted = PersistentAssetFiles.deleteUnreferenced(
            filesDir = filesDir,
            uriStrings = listOf(
                oldAvatarUri,
                sharedAvatarUri,
                sharedBgUri,
                PersistentAssetFiles.toFileUriString(externalFile)
            ),
            settings = settingsUserStillHoldsAvatar,
        )
        assertEquals(setOf("avatars/old.jpg"), deleted)
        assertFalse(oldAvatar.exists())
        assertTrue(sharedAvatar.isFile)
        assertTrue(sharedBg.isFile)
        assertTrue(externalFile.isFile)

        // 移除最后引用后全部安全删除
        val emptySettings = Settings(
            displaySetting = DisplaySetting(userAvatar = Avatar.Dummy),
            assistants = listOf(Assistant(id = Uuid.random(), avatar = Avatar.Dummy, background = null)),
        )
        val deletedFinal = PersistentAssetFiles.deleteUnreferenced(
            filesDir = filesDir,
            uriStrings = listOf(sharedAvatarUri, sharedBgUri, "https://example.com/a.png"),
            settings = emptySettings,
        )
        assertEquals(setOf("avatars/shared.jpg", "backgrounds/shared.png"), deletedFinal)
        assertFalse(sharedAvatar.exists())
        assertFalse(sharedBg.exists())
    }

    @Test
    fun `pruneOrphanAssets removes stale orphans and temp files while sparing active and recent files`() {
        val now = 1_000_000_000L
        val grace = 5L * 60 * 1000

        val activeAvatar = createFile("avatars/active.jpg").apply { setLastModified(now - grace * 10) }
        val activeBg = createFile("backgrounds/active-bg.png").apply { setLastModified(now - grace * 10) }
        val staleOrphanAvatar = createFile("avatars/orphan-old.jpg").apply { setLastModified(now - grace - 1_000) }
        val recentOrphanAvatar = createFile("avatars/orphan-new.jpg").apply { setLastModified(now - 10_000) }
        val staleTmpFile = createFile("avatars/leftover.jpg.tmp").apply { setLastModified(now - grace - 1_000) }
        val recentTmpFile = createFile("avatars/writing.jpg.tmp").apply { setLastModified(now - 10_000) }
        val staleOrphanBg = createFile("backgrounds/orphan-bg.png").apply { setLastModified(now - grace - 1_000) }
        val uploadFile = createFile("upload/chat-image.jpg").apply { setLastModified(now - grace * 10) }

        val externalTarget = temp.newFile("real-user-file.jpg").apply { writeText("do-not-delete") }
        val symlinkInAvatars = File(filesDir, "avatars/link.jpg")
        Files.createSymbolicLink(symlinkInAvatars.toPath(), externalTarget.toPath())

        val settings = Settings(
            displaySetting = DisplaySetting(
                userAvatar = Avatar.Image(PersistentAssetFiles.toFileUriString(activeAvatar)),
            ),
            assistants = listOf(
                Assistant(
                    id = Uuid.random(),
                    background = PersistentAssetFiles.toFileUriString(activeBg),
                )
            ),
        )

        val result = PersistentAssetFiles.pruneOrphanAssets(
            filesDir = filesDir,
            settings = settings,
            nowMillis = now,
            gracePeriodMillis = grace,
        )

        assertEquals(4, result.deletedCount)
        assertEquals(0, result.failedCount)

        // 活跃资源、宽限期内的普通文件与临时文件、upload 目录文件、软链指向的外部真实文件必须完好保留
        assertTrue(activeAvatar.isFile)
        assertTrue(activeBg.isFile)
        assertTrue(recentOrphanAvatar.isFile)
        assertTrue(recentTmpFile.isFile)
        assertTrue(uploadFile.isFile)
        assertTrue(externalTarget.isFile)

        // 过期的孤儿文件、临时文件、软链本身已清理
        assertFalse(staleOrphanAvatar.exists())
        assertFalse(staleTmpFile.exists())
        assertFalse(staleOrphanBg.exists())
        assertFalse(Files.exists(symlinkInAvatars.toPath(), LinkOption.NOFOLLOW_LINKS))
    }

    @Test
    fun `buildSafeImageFileName sanitizes paths and resolves extensions from MIME or sniff`() {
        assertEquals(
            "id.jpg",
            PersistentAssetFiles.buildSafeImageFileName(
                displayName = "Screenshot_2026.01.01",
                mimeType = "image/jpeg",
                uuid = "id",
            ),
        )
        assertEquals(
            "id.png",
            PersistentAssetFiles.buildSafeImageFileName(
                displayName = "primary:Download/v1.0/photo",
                mimeType = null,
                sniffedMimeType = "image/png",
                uuid = "id",
            ),
        )
        assertTrue(PersistentAssetFiles.needsImageMimeSniff("Screenshot_2026.01.01", null))
        assertTrue(PersistentAssetFiles.needsImageMimeSniff("primary:Download/v1.0/photo", null))
        assertFalse(PersistentAssetFiles.needsImageMimeSniff("avatar.webp", null))
        assertFalse(PersistentAssetFiles.needsImageMimeSniff("photo", "image/jpeg"))
    }

    @Test
    fun `backup manager includes avatars and backgrounds and skips temp files`() {
        assertNotNull(BackupManager.ATTACHMENT_FOLDERS)
        assertTrue(FileFolders.AVATARS in BackupManager.ATTACHMENT_FOLDERS)
        assertTrue(FileFolders.BACKGROUNDS in BackupManager.ATTACHMENT_FOLDERS)

        assertTrue(BackupManager.shouldSkipBackupFile(FileFolders.AVATARS, "asset_123.tmp"))
        assertTrue(BackupManager.shouldSkipBackupFile(FileFolders.BACKGROUNDS, "bg.tmp"))
        assertTrue(BackupManager.shouldSkipBackupFile(FileFolders.MEDIA_CREATION, "video.part"))
        assertFalse(BackupManager.shouldSkipBackupFile(FileFolders.AVATARS, "avatar.jpg"))
        assertFalse(BackupManager.shouldSkipBackupFile(FileFolders.UPLOAD, "note.tmp"))
    }

    @Test
    fun `coordinator protects active upload avatars on deleteAll, deleteOlderThan, and single delete`() = runBlocking {
        val (store, scope) = openTestSettingsStore("coordinator_protect.preferences_pb")
        try {
            val dao = FakeManagedFileDAO()
            val repository = FilesRepository(dao)
            val reader = DocumentReader(File(temp.root, "cache"))
            val coordinator = PersistentAssetFiles.Coordinator(
                filesDir = filesDir,
                repository = repository,
                documentReader = reader,
                settingsStore = store,
            )

            val legacyAvatar = createFile("upload/legacy-avatar.jpg", "avatar")
            val oldChatFile = createFile("upload/old-chat.jpg", "old-chat")
            val newChatFile = createFile("upload/new-chat.jpg", "new-chat")

            val avatarEntity = repository.insert(managedEntity("upload/legacy-avatar.jpg", createdAt = 100L))
            repository.insert(managedEntity("upload/old-chat.jpg", createdAt = 100L))
            repository.insert(managedEntity("upload/new-chat.jpg", createdAt = 9_000L))

            store.update { settings ->
                settings.copy(
                    assistants = listOf(
                        Assistant(
                            id = Uuid.random(),
                            avatar = Avatar.Image(PersistentAssetFiles.toFileUriString(legacyAvatar)),
                        )
                    )
                )
            }

            // 场景 1：人为阻断 avatars 目录创建，验证即使迁移失败，单条 delete / deleteOlderThan / deleteAll 仍保护该旧头像
            val blocker = File(filesDir, FileFolders.AVATARS).apply { writeText("blocker") }

            assertFalse(coordinator.deleteManagedEntity(avatarEntity.id))
            assertTrue(legacyAvatar.isFile)
            assertNotNull(repository.getById(avatarEntity.id))

            assertTrue(coordinator.deleteOlderThanInFolder(FileFolders.UPLOAD, cutoffMillis = 5_000L))
            assertTrue(legacyAvatar.isFile)
            assertFalse(oldChatFile.exists())
            assertTrue(newChatFile.isFile)

            assertTrue(coordinator.deleteAllInFolder(FileFolders.UPLOAD))
            assertTrue(legacyAvatar.isFile)
            assertFalse(newChatFile.exists())
            assertEquals(
                listOf("upload/legacy-avatar.jpg"),
                repository.listByFolder(FileFolders.UPLOAD).first().map { it.relativePath }
            )

            // 场景 2：移除阻断后再次 deleteAll，自动先迁移至 avatars/ 并清空 upload/ 与 DB
            assertTrue(blocker.delete())
            val anotherChat = createFile("upload/another.jpg", "chat")
            repository.insert(managedEntity("upload/another.jpg", createdAt = 10_000L))

            assertTrue(coordinator.deleteAllInFolder(FileFolders.UPLOAD))
            assertFalse(anotherChat.exists())
            assertFalse(legacyAvatar.exists())
            assertTrue(File(filesDir, "avatars/legacy-avatar.jpg").isFile)
            assertTrue(repository.listByFolder(FileFolders.UPLOAD).first().isEmpty())
            assertEquals(
                Avatar.Image(PersistentAssetFiles.toFileUriString(File(filesDir, "avatars/legacy-avatar.jpg"))),
                store.awaitLoaded().assistants.single().avatar,
            )
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `coordinator deleteAssetsIfUnreferenced checks live SettingsStore and cleans legacy upload DB row`() =
        runBlocking {
            val (store, scope) = openTestSettingsStore("coordinator_delete.preferences_pb")
            try {
                val dao = FakeManagedFileDAO()
                val repository = FilesRepository(dao)
                val reader = DocumentReader(File(temp.root, "cache"))
                val coordinator = PersistentAssetFiles.Coordinator(
                    filesDir = filesDir,
                    repository = repository,
                    documentReader = reader,
                    settingsStore = store,
                )

                val activeAvatar = createFile("avatars/active.jpg", "active")
                val replacedLegacyAvatar = createFile("upload/replaced.jpg", "replaced")
                repository.insert(managedEntity("upload/replaced.jpg", createdAt = 100L))

                store.update { settings ->
                    settings.copy(
                        displaySetting = DisplaySetting(
                            userAvatar = Avatar.Image(PersistentAssetFiles.toFileUriString(activeAvatar)),
                        )
                    )
                }

                val deleted = coordinator.deleteAssetsIfUnreferenced(
                    urls = listOf(
                        PersistentAssetFiles.toFileUriString(activeAvatar),
                        PersistentAssetFiles.toFileUriString(replacedLegacyAvatar),
                    )
                )

                assertEquals(setOf("upload/replaced.jpg"), deleted)
                assertTrue(activeAvatar.isFile)
                assertFalse(replacedLegacyAvatar.exists())
                assertNull(repository.getByPath("upload/replaced.jpg"))
            } finally {
                scope.cancel()
            }
        }

    private fun managedEntity(relativePath: String, createdAt: Long): ManagedFileEntity =
        ManagedFileEntity(
            folder = relativePath.substringBefore('/'),
            relativePath = relativePath,
            displayName = relativePath.substringAfter('/'),
            mimeType = "image/jpeg",
            sizeBytes = 10L,
            createdAt = createdAt,
            updatedAt = createdAt,
        )

    private class FakeManagedFileDAO : ManagedFileDAO {
        private var nextId = 1L
        private val state = MutableStateFlow<List<ManagedFileEntity>>(emptyList())

        override suspend fun insert(file: ManagedFileEntity): Long {
            val existing = state.value.find { it.relativePath == file.relativePath }
            val assignedId = if (file.id > 0L) file.id else existing?.id ?: nextId++
            val stored = file.copy(id = assignedId)
            state.value = state.value.filterNot { it.id == assignedId || it.relativePath == file.relativePath } + stored
            return assignedId
        }

        override suspend fun update(file: ManagedFileEntity) {
            state.value = state.value.map { if (it.id == file.id) file else it }
        }

        override suspend fun getById(id: Long): ManagedFileEntity? = state.value.find { it.id == id }

        override suspend fun getByPath(relativePath: String): ManagedFileEntity? =
            state.value.find { it.relativePath == relativePath }

        override fun listByFolder(folder: String): Flow<List<ManagedFileEntity>> =
            state.map { list -> list.filter { it.folder == folder }.sortedByDescending { it.createdAt } }

        override suspend fun deleteById(id: Long): Int {
            val before = state.value.size
            state.value = state.value.filterNot { it.id == id }
            return before - state.value.size
        }

        override suspend fun deleteByPath(relativePath: String): Int {
            val before = state.value.size
            state.value = state.value.filterNot { it.relativePath == relativePath }
            return before - state.value.size
        }

        override suspend fun deleteByFolder(folder: String): Int {
            val before = state.value.size
            state.value = state.value.filterNot { it.folder == folder }
            return before - state.value.size
        }
    }
}
