package me.rerere.rikkahub.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateCheckerTest {

    @Test
    fun `parseLatestUpdateInfo prefers highest dated build tag and filters apk assets`() {
        val releases = listOf(
            GitHubRelease(
                tagName = "rikka-latest",
                prerelease = true,
                publishedAt = "2027-01-01T07:50:16Z",
                body = "floating",
                assets = listOf(
                    GitHubReleaseAsset("app-github-universal-release.apk", "https://example.com/latest.apk", 1000L),
                ),
            ),
            GitHubRelease(
                tagName = "rikka-20270103-09",
                prerelease = true,
                publishedAt = "2027-01-03T01:00:00Z",
                body = "build 9",
                assets = listOf(
                    GitHubReleaseAsset("app-github-arm64-v8a-release.apk", "https://example.com/9.apk", 1024L),
                ),
            ),
            GitHubRelease(
                tagName = "rikka-20270103-10",
                prerelease = true,
                publishedAt = "2027-01-03T02:00:00Z",
                body = "build 10 notes",
                assets = listOf(
                    GitHubReleaseAsset("app-github-arm64-v8a-release.apk", "https://example.com/10.apk", 17331942L),
                    GitHubReleaseAsset("mapping.txt", "https://example.com/mapping.txt", 222691133L),
                ),
            ),
            GitHubRelease(
                tagName = "rikka-20270104-01",
                draft = true,
                publishedAt = "2027-01-04T00:00:00Z",
                assets = listOf(
                    GitHubReleaseAsset("app-github-arm64-v8a-release.apk", "https://example.com/draft.apk", 1024L),
                ),
            ),
        )

        val info = parseLatestUpdateInfo(releases)
        assertNotNull(info)
        info!!
        assertEquals("rikka-20270103-10", info.version)
        assertEquals("2027-01-03T02:00:00Z", info.publishedAt)
        assertEquals("build 10 notes", info.changelog)
        assertEquals(1, info.downloads.size)
        assertEquals("app-github-arm64-v8a-release.apk", info.downloads[0].name)
        assertEquals("https://example.com/10.apk", info.downloads[0].url)
        assertEquals("16.5 MB", info.downloads[0].size)
    }

    @Test
    fun `parseLatestUpdateInfo falls back to semver release and ignores floating tag`() {
        val floatingOnly = listOf(
            GitHubRelease(
                tagName = "rikka-latest",
                prerelease = true,
                assets = listOf(GitHubReleaseAsset("app.apk", "https://example.com/app.apk", 1024L)),
            ),
        )
        assertNull(parseLatestUpdateInfo(floatingOnly))

        val withSemver = floatingOnly + GitHubRelease(
            tagName = "v3.6.0",
            name = "Release 3.6.0",
            publishedAt = "2027-01-05T00:00:00Z",
            assets = listOf(GitHubReleaseAsset("rikkahub-3.6.0-arm64-v8a.apk", "https://example.com/3.6.0.apk", 2048L)),
        )
        val info = parseLatestUpdateInfo(withSemver)
        assertNotNull(info)
        assertEquals("v3.6.0", info!!.version)
        assertEquals("Release 3.6.0", info.changelog)
        assertEquals("2.0 KB", info.downloads[0].size)
    }

    @Test
    fun `isNewerUpdate handles dated build tags and semver`() {
        assertTrue(isNewerUpdate("rikka-20270103-02", "3.5.2", "rikka-20270103-01"))
        assertTrue(isNewerUpdate("rikka-20270103-10", "3.5.2", "rikka-20270103-09"))
        assertTrue(isNewerUpdate("rikka-20270104-01", "3.5.2", "rikka-20270103-99"))
        assertFalse(isNewerUpdate("rikka-20270103-01", "3.5.2", "rikka-20270103-01"))
        assertFalse(isNewerUpdate("rikka-20270103-01", "3.5.2", "rikka-20270103-02"))
        assertTrue(isNewerUpdate("rikka-20270103-01", "3.5.2", ""))
        assertFalse(isNewerUpdate("rikka-latest", "3.5.2", ""))
        assertTrue(isNewerUpdate("3.5.3", "3.5.2", ""))
        assertTrue(isNewerUpdate("v3.5.3", "3.5.2", ""))
        assertFalse(isNewerUpdate("3.5.2", "3.5.2", ""))
    }

    @Test
    fun `formatFileSize formats bytes kilobytes and megabytes`() {
        assertEquals("", formatFileSize(0L))
        assertEquals("512 B", formatFileSize(512L))
        assertEquals("1.5 KB", formatFileSize(1536L))
        assertEquals("16.5 MB", formatFileSize(17331942L))
    }
}
