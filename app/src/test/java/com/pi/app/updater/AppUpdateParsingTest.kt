package com.pi.app.updater

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdateParsingTest {

    @Test
    fun `isNewerVersion compares core semver and pre-release tags accurately`() {
        assertTrue(AppUpdateParsing.isNewerVersion("2.0.61", "v2.0.62"))
        assertFalse(AppUpdateParsing.isNewerVersion("2.0.61", "v2.0.61"))
        assertFalse(AppUpdateParsing.isNewerVersion("2.1.0", "2.1.0-beta.5"))
        assertTrue(AppUpdateParsing.isNewerVersion("2.1.0-beta.5", "2.1.0"))
        assertTrue(AppUpdateParsing.isNewerVersion("2.0.99", "2.1.0-beta.5"))
        assertTrue(AppUpdateParsing.isNewerVersion("2.1.0-beta.2", "2.1.0-beta.10"))
        assertFalse(AppUpdateParsing.isNewerVersion("2.1.0-beta.10", "2.1.0-beta.2"))
    }

    @Test
    fun `selectReleaseAssets finds checksums even when release apk appears first`() {
        val selected = AppUpdateParsing.selectReleaseAssets(
            listOf(
                ReleaseAssetEntry(
                    name = "piDroid-v2.0.62-release.apk",
                    downloadUrl = "https://example.com/piDroid-v2.0.62-release.apk",
                    size = 10_000_000L,
                    digest = "sha256:${"a".repeat(64)}"
                ),
                ReleaseAssetEntry(
                    name = "checksums.txt",
                    downloadUrl = "https://example.com/checksums.txt",
                    size = 128L
                )
            )
        )
        assertNotNull(selected)
        assertEquals("https://example.com/piDroid-v2.0.62-release.apk", selected?.downloadUrl)
        assertEquals("https://example.com/checksums.txt", selected?.checksumsUrl)
        assertEquals("a".repeat(64), selected?.expectedSha256)
    }

    @Test
    fun `parseChecksums matches exact filename only`() {
        val digestA = "0123456789abcdef".repeat(4)
        val digestB = "fedcba9876543210".repeat(4)
        val body = """
            $digestA  piDroid-v2.0.62.apk
            $digestB *dist/other.apk
        """.trimIndent()
        assertEquals(digestA, AppUpdateParsing.parseChecksums(body, "piDroid-v2.0.62.apk"))
        assertEquals(digestB, AppUpdateParsing.parseChecksums(body, "other.apk"))
        assertNull(AppUpdateParsing.parseChecksums(body, "missing.apk"))
    }
}
