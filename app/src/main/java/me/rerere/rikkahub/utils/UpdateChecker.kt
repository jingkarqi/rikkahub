package me.rerere.rikkahub.utils

import android.app.DownloadManager
import android.content.Context
import android.os.Environment
import android.widget.Toast
import androidx.core.net.toUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import me.rerere.common.http.await
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.BuildConfig
import me.rerere.rikkahub.data.datastore.Settings
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.Locale

private const val GITHUB_RELEASES_API_URL = "https://api.github.com/repos/jingkarqi/rikkahub/releases?per_page=10"
private val BUILD_TAG_REGEX = Regex("""^rikka-(\d{8})-(\d+)$""")
private val SEMVER_TAG_REGEX = Regex("""^v?(\d+\.\d+(?:\.\d+)?(?:-[0-9A-Za-z.-]+)?(?:\+[0-9A-Za-z.-]+)?)$""")

class UpdateChecker(
    private val client: OkHttpClient,
    appScope: AppScope,
) {
    private val json = Json { ignoreUnknownKeys = true }

    val updateState: StateFlow<UiState<UpdateInfo>> = checkUpdate().stateIn(
        scope = appScope,
        started = SharingStarted.Lazily,
        initialValue = UiState.Loading,
    )

    /**
     * 要展示给用户的更新状态：Play 版、设置还没加载完、用户暂时关闭了更新提醒时都不检查，保持 Loading。
     */
    fun visibleUpdateState(settings: Flow<Settings>): Flow<UiState<UpdateInfo>> = settings
        .map { settings ->
            !BuildConfig.IS_PLAY_STORE &&
                !settings.init &&
                settings.displaySetting.updateCheckDisabledUntilEpochMillis <= System.currentTimeMillis()
        }
        .distinctUntilChanged()
        .flatMapLatest { enabled ->
            if (enabled) updateState else flowOf(UiState.Loading)
        }

    private fun checkUpdate(): Flow<UiState<UpdateInfo>> = flow {
        emit(UiState.Loading)
        val info = client.newCall(
            Request.Builder()
                .url(GITHUB_RELEASES_API_URL)
                .get()
                .addHeader("Accept", "application/vnd.github+json")
                .addHeader("X-GitHub-Api-Version", "2022-11-28")
                .addHeader(
                    "User-Agent",
                    "RikkaHub ${BuildConfig.VERSION_NAME} #${BuildConfig.VERSION_CODE}"
                )
                .build()
        ).await().use { response ->
            if (!response.isSuccessful) {
                throw Exception("Failed to fetch update info (HTTP ${response.code})")
            }
            val releases = json.decodeFromString<List<GitHubRelease>>(response.body.string())
            parseLatestUpdateInfo(releases)
        }
        if (info != null) {
            emit(UiState.Success(data = info))
        }
    }.catch {
        emit(UiState.Error(Exception("Failed to fetch update info", it)))
    }.flowOn(Dispatchers.IO)

    fun downloadUpdate(context: Context, download: UpdateDownload) {
        runCatching {
            val request = DownloadManager.Request(download.url.toUri()).apply {
                // 设置下载时通知栏的标题和描述
                setTitle(download.name)
                setDescription("正在下载更新包...")
                // 下载完成后通知栏可见
                setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                // 设置文件保存路径
                setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, download.name)
                // 允许下载的文件类型
                setMimeType("application/vnd.android.package-archive")
            }
            // 获取系统的DownloadManager
            val dm = context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
            dm.enqueue(request)
            // 你可以保存返回的downloadId到本地，以便后续查询下载进度或状态
        }.onFailure {
            Toast.makeText(context, "Failed to update", Toast.LENGTH_SHORT).show()
            context.openUrl(download.url) // 跳转到下载页面
        }
    }
}

@Serializable
internal data class GitHubRelease(
    @SerialName("tag_name") val tagName: String,
    val name: String = "",
    val draft: Boolean = false,
    val prerelease: Boolean = false,
    @SerialName("published_at") val publishedAt: String? = null,
    @SerialName("created_at") val createdAt: String? = null,
    val body: String? = null,
    val assets: List<GitHubReleaseAsset> = emptyList(),
)

@Serializable
internal data class GitHubReleaseAsset(
    val name: String,
    @SerialName("browser_download_url") val browserDownloadUrl: String,
    val size: Long = 0L,
)

@Serializable
data class UpdateDownload(
    val name: String,
    val url: String,
    val size: String
)

@Serializable
data class UpdateInfo(
    val version: String,
    val publishedAt: String,
    val changelog: String,
    val downloads: List<UpdateDownload>
)

private data class BuildTag(val date: Int, val sequence: Int) : Comparable<BuildTag> {
    override fun compareTo(other: BuildTag): Int {
        val dateCmp = date.compareTo(other.date)
        return if (dateCmp != 0) dateCmp else sequence.compareTo(other.sequence)
    }
}

private fun parseBuildTag(tag: String): BuildTag? {
    val match = BUILD_TAG_REGEX.matchEntire(tag.trim()) ?: return null
    val date = match.groupValues[1].toIntOrNull() ?: return null
    val seq = match.groupValues[2].toIntOrNull() ?: return null
    return BuildTag(date, seq)
}

private fun parseSemverTag(tag: String): Version? {
    val match = SEMVER_TAG_REGEX.matchEntire(tag.trim()) ?: return null
    return Version(match.groupValues[1])
}

internal fun parseLatestUpdateInfo(releases: List<GitHubRelease>): UpdateInfo? {
    val candidates = releases.filter { release ->
        !release.draft && release.assets.any { it.name.endsWith(".apk", ignoreCase = true) }
    }
    if (candidates.isEmpty()) return null

    // 优先选择按日期+序号发布的 rikka-YYYYMMDD-NN 版本，其次回退到语义化版本号 tag
    val selected = candidates
        .mapNotNull { release -> parseBuildTag(release.tagName)?.let { it to release } }
        .maxByOrNull { it.first }
        ?.second
        ?: candidates
            .mapNotNull { release -> parseSemverTag(release.tagName)?.let { it to release } }
            .maxByOrNull { it.first }
            ?.second
        ?: return null

    val apkDownloads = selected.assets
        .filter { it.name.endsWith(".apk", ignoreCase = true) }
        .map { asset ->
            UpdateDownload(
                name = asset.name,
                url = asset.browserDownloadUrl,
                size = formatFileSize(asset.size),
            )
        }

    return UpdateInfo(
        version = selected.tagName,
        publishedAt = selected.publishedAt ?: selected.createdAt.orEmpty(),
        changelog = selected.body?.takeIf { it.isNotBlank() } ?: selected.name,
        downloads = apkDownloads,
    )
}

internal fun isNewerUpdate(
    latestTag: String,
    currentVersion: String,
    currentBuildTag: String,
): Boolean {
    val latestBuildTag = parseBuildTag(latestTag)
    if (latestBuildTag != null) {
        val currentParsedBuildTag = parseBuildTag(currentBuildTag)
        return if (currentParsedBuildTag != null) {
            latestBuildTag > currentParsedBuildTag
        } else {
            // 从未包含 BUILD_TAG 的旧构建（如早期 rikka-latest）升级到首个按日期+序号发布的版本
            true
        }
    }

    val latestSemver = parseSemverTag(latestTag) ?: return false
    return latestSemver > Version(currentVersion)
}

internal fun formatFileSize(bytes: Long): String {
    if (bytes <= 0L) return ""
    val kb = bytes / 1024.0
    val mb = kb / 1024.0
    return when {
        mb >= 1.0 -> String.format(Locale.US, "%.1f MB", mb)
        kb >= 1.0 -> String.format(Locale.US, "%.1f KB", kb)
        else -> "$bytes B"
    }
}

/**
 * 版本号值类，封装版本号字符串并提供比较功能
 *
 * 支持完整的 SemVer 规范：MAJOR.MINOR.PATCH[-prerelease][+build]
 * - 预发布版本优先级低于正式版：1.0.0-alpha < 1.0.0
 * - 预发布标识符按段逐个比较：数字按数值比较，字符串按字典序比较
 * - 预发布标识符优先级：alpha < beta < rc（通过字典序自然满足）
 * - build metadata（+号后面的部分）不影响优先级比较
 */
@JvmInline
value class Version(val value: String) : Comparable<Version> {

    private fun parse(): ParsedVersion {
        // 去掉 build metadata（+号后面的部分）
        val withoutBuild = value.split("+").first()
        // 分离主版本号和预发布标识符
        val hyphenIndex = withoutBuild.indexOf('-')
        val (coreStr, prereleaseStr) = if (hyphenIndex >= 0) {
            withoutBuild.substring(0, hyphenIndex) to withoutBuild.substring(hyphenIndex + 1)
        } else {
            withoutBuild to null
        }
        val core = coreStr.split(".").map { it.toIntOrNull() ?: 0 }
        val prerelease = prereleaseStr?.split(".")
        return ParsedVersion(core, prerelease)
    }

    override fun compareTo(other: Version): Int {
        val a = this.parse()
        val b = other.parse()

        // 先比较主版本号
        val maxLen = maxOf(a.core.size, b.core.size)
        for (i in 0 until maxLen) {
            val ap = if (i < a.core.size) a.core[i] else 0
            val bp = if (i < b.core.size) b.core[i] else 0
            if (ap != bp) return ap.compareTo(bp)
        }

        // 主版本号相同时比较预发布标识符
        // 有预发布标识符的版本优先级低于没有的：1.0.0-alpha < 1.0.0
        return when {
            a.prerelease == null && b.prerelease == null -> 0
            a.prerelease != null && b.prerelease == null -> -1
            a.prerelease == null && b.prerelease != null -> 1
            else -> comparePrerelease(a.prerelease!!, b.prerelease!!)
        }
    }

    companion object {
        fun compare(version1: String, version2: String): Int {
            return Version(version1).compareTo(Version(version2))
        }

        private fun comparePrerelease(a: List<String>, b: List<String>): Int {
            val maxLen = maxOf(a.size, b.size)
            for (i in 0 until maxLen) {
                // 字段少的优先级更低：1.0.0-alpha < 1.0.0-alpha.1
                if (i >= a.size) return -1
                if (i >= b.size) return 1

                val aNum = a[i].toIntOrNull()
                val bNum = b[i].toIntOrNull()

                val cmp = when {
                    // 都是字：按数值比较
                    aNum != null && bNum != null -> aNum.compareTo(bNum)
                    // 数字优先级低于字符串
                    aNum != null -> -1
                    bNum != null -> 1
                    // 都是字符串：按字典序比较
                    else -> a[i].compareTo(b[i])
                }
                if (cmp != 0) return cmp
            }
            return 0
        }
    }
}

private data class ParsedVersion(
    val core: List<Int>,
    val prerelease: List<String>?,
)

// 扩展操作符函数，使比较更直观
operator fun String.compareTo(other: Version): Int = Version(this).compareTo(other)
operator fun Version.compareTo(other: String): Int = this.compareTo(Version(other))
