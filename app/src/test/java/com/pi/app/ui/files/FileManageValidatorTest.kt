package com.pi.app.ui.files

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FileManageValidatorTest {

    @Test
    fun `isGitName matches case and trailing dot or space variants`() {
        assertTrue(FileManageValidator.isGitName(".git"))
        assertTrue(FileManageValidator.isGitName(".GIT"))
        assertTrue(FileManageValidator.isGitName(".git."))
        assertTrue(FileManageValidator.isGitName(".git.. "))
        assertFalse(FileManageValidator.isGitName(".gitignore"))
        assertFalse(FileManageValidator.isGitName("git"))
    }

    @Test
    fun `validateEntryName accepts normal names and rejects invalid ones`() {
        assertNull(FileManageValidator.validateEntryName("notes.md"))
        assertNull(FileManageValidator.validateEntryName("新文件夹 01"))
        assertNull(FileManageValidator.validateEntryName(".env.local"))

        assertNotNull(FileManageValidator.validateEntryName(""))
        assertNotNull(FileManageValidator.validateEntryName("   "))
        assertNotNull(FileManageValidator.validateEntryName("."))
        assertNotNull(FileManageValidator.validateEntryName(".."))
        assertNotNull(FileManageValidator.validateEntryName("a/b"))
        assertNotNull(FileManageValidator.validateEntryName("a\\b"))
        assertNotNull(FileManageValidator.validateEntryName("bad\u0000name"))
        assertNotNull(FileManageValidator.validateEntryName(".git"))
        assertNotNull(FileManageValidator.validateEntryName(".GIT."))
    }

    @Test
    fun `validateMove rejects moving a folder into itself or a descendant`() {
        assertNotNull(
            FileManageValidator.validateMove(
                sourcePath = "D:/work/repo/src",
                sourceIsDir = true,
                destinationDir = "D:/work/repo/src",
                newName = "src"
            )
        )
        assertNotNull(
            FileManageValidator.validateMove(
                sourcePath = "D:\\work\\repo\\src",
                sourceIsDir = true,
                destinationDir = "d:/work/repo/SRC/sub/deep",
                newName = "src"
            )
        )
        // 同前缀但不是子目录（src -> src-backup）必须放行
        assertNull(
            FileManageValidator.validateMove(
                sourcePath = "D:/work/repo/src",
                sourceIsDir = true,
                destinationDir = "D:/work/repo/src-backup",
                newName = "src"
            )
        )
        // 同目录重命名（父目录不同且不是自身子目录）放行
        assertNull(
            FileManageValidator.validateMove(
                sourcePath = "D:/work/repo/src",
                sourceIsDir = true,
                destinationDir = "D:/work/repo",
                newName = "src-v2"
            )
        )
        // 文件移动不受文件夹自包含限制
        assertNull(
            FileManageValidator.validateMove(
                sourcePath = "D:/work/repo/a.txt",
                sourceIsDir = false,
                destinationDir = "D:/work/repo/docs",
                newName = "a.txt"
            )
        )
    }
}
