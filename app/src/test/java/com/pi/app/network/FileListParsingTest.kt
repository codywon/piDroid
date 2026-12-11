package com.pi.app.network

import com.pi.app.data.model.FileEntry
import com.pi.app.data.model.FileMeta
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * 针对 [FileListParsing] 与相关数据模型的纯 JVM 单元测试。
 * 遵循项目规范：不依赖 Android 运行时 (android.* / Context / Uri)。
 */
class FileListParsingTest {

    @Test
    fun `parseListing parses full directory payload with mixed entries and links`() {
        val json = """
            {
              "path": "/workspace/demo",
              "entries": [
                {
                  "name": "README.md",
                  "isDir": false,
                  "size": 1024,
                  "modified": "2026-11-01T12:00:00Z"
                },
                {
                  "name": "src",
                  "isDir": true,
                  "size": 0,
                  "modified": ""
                },
                {
                  "name": "node_modules",
                  "isDir": true,
                  "size": 0,
                  "modified": "",
                  "hidden": "ignored"
                },
                {
                  "name": "shared_lib",
                  "isDir": true,
                  "size": 0,
                  "modified": "",
                  "outsideLinkTarget": "/outside/shared",
                  "outsideLinkEncloses": true
                }
              ]
            }
        """.trimIndent()

        val listing = FileListParsing.parseListing(json)
        assertNotNull("Listing should parse successfully", listing)
        assertEquals("/workspace/demo", listing!!.path)
        assertEquals(4, listing.entries.size)

        // 验证目录在前，文件在后
        val first = listing.entries[0]
        assertTrue("First entry must be a directory", first.isDir)

        val linkEntry = listing.entries.firstOrNull { it.name == "shared_lib" }
        assertNotNull(linkEntry)
        assertTrue(linkEntry!!.isDir)
        assertTrue(linkEntry.isOutsideLink)
        assertEquals("/outside/shared", linkEntry.outsideLinkTarget)
        assertTrue(linkEntry.outsideLinkEncloses)

        val hiddenEntry = listing.entries.firstOrNull { it.name == "node_modules" }
        assertNotNull(hiddenEntry)
        assertEquals("ignored", hiddenEntry!!.hidden)

        val fileEntry = listing.entries.firstOrNull { it.name == "README.md" }
        assertNotNull(fileEntry)
        assertFalse(fileEntry!!.isDir)
        assertEquals(1024L, fileEntry.size)
    }

    @Test
    fun `parseListing handles empty directory gracefully`() {
        val json = """{"path": "/empty/dir", "entries": []}"""
        val listing = FileListParsing.parseListing(json)
        assertNotNull(listing)
        assertEquals("/empty/dir", listing!!.path)
        assertTrue(listing.entries.isEmpty())
    }

    @Test
    fun `parseListing returns null on error payload and parseError extracts message`() {
        val json = """{"error": "Access denied", "status": 403}"""
        val listing = FileListParsing.parseListing(json)
        assertNull("Error payload must yield null listing", listing)

        val errorMsg = FileListParsing.parseError(json)
        assertEquals("Access denied", errorMsg)
    }

    @Test
    fun `parseIndexMatches correctly extracts matches list`() {
        val json = """
            {
              "matches": [
                { "path": "src/App.tsx", "isDir": false },
                { "path": "docs", "isDir": true }
              ]
            }
        """.trimIndent()

        val matches = FileListParsing.parseIndexMatches(json)
        assertEquals(2, matches.size)
        assertEquals("src/App.tsx", matches[0].path)
        assertFalse(matches[0].isDir)
        assertEquals("docs", matches[1].path)
        assertTrue(matches[1].isDir)
    }

    @Test
    fun `joinPath combines paths and rejects parent traversal`() {
        assertEquals("src/components/App.tsx", FileListParsing.joinPath("src", "components/App.tsx"))
        assertEquals("src/components/App.tsx", FileListParsing.joinPath("src/", "/components/App.tsx"))
        assertEquals("D:/project/src", FileListParsing.joinPath("D:/project", "src"))
        assertEquals("C:/file.txt", FileListParsing.joinPath("C:", "file.txt"))

        try {
            FileListParsing.joinPath("/safe/root", "../escape.txt")
            fail("Must throw IllegalArgumentException for .. traversal")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains(".."))
        }

        try {
            FileListParsing.joinPath("/safe/root", "sub/../../escape.txt")
            fail("Must throw IllegalArgumentException for .. traversal")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains(".."))
        }
    }

    @Test
    fun `parentPath resolves parents across POSIX, Windows and UNC`() {
        // POSIX
        assertEquals("/a/b", FileListParsing.parentPath("/a/b/c"))
        assertEquals("/a", FileListParsing.parentPath("/a/b"))
        assertEquals("/", FileListParsing.parentPath("/a"))
        assertNull(FileListParsing.parentPath("/"))

        // Windows Drive
        assertEquals("D:/work/project", FileListParsing.parentPath("D:/work/project/file.txt"))
        assertEquals("D:/work", FileListParsing.parentPath("D:/work/project"))
        assertEquals("D:/", FileListParsing.parentPath("D:/work"))
        assertNull(FileListParsing.parentPath("D:/"))
        assertNull(FileListParsing.parentPath("D:"))

        // UNC
        assertEquals("//host/share/sub", FileListParsing.parentPath("//host/share/sub/deep"))
        assertEquals("//host/share", FileListParsing.parentPath("//host/share/sub"))
        assertNull(FileListParsing.parentPath("//host/share"))
    }

    @Test
    fun `displayName extracts clean terminal segment`() {
        assertEquals("README.md", FileListParsing.displayName("/workspace/README.md"))
        assertEquals("sub", FileListParsing.displayName("D:/workspace/sub/"))
        assertEquals("file.txt", FileListParsing.displayName("file.txt"))
        assertEquals("", FileListParsing.displayName(""))
    }

    @Test
    fun `relativePath strips cwd accurately`() {
        // POSIX
        assertEquals("src/main.rs", FileListParsing.relativePath("/home/user/repo/src/main.rs", "/home/user/repo"))
        assertEquals("src/main.rs", FileListParsing.relativePath("/home/user/repo/src/main.rs", "/home/user/repo/"))
        assertEquals("", FileListParsing.relativePath("/home/user/repo", "/home/user/repo"))

        // Windows Case Insensitive
        assertEquals("src/App.tsx", FileListParsing.relativePath("D:/Project/src/App.tsx", "d:/project"))

        // Outside cwd
        assertEquals("/other/path/file.txt", FileListParsing.relativePath("/other/path/file.txt", "/home/user/repo"))
    }

    @Test
    fun `sortEntries keeps directories before files and sorts case-insensitively`() {
        val entries = listOf(
            FileEntry(name = "zebra.txt", isDir = false),
            FileEntry(name = "Alpha", isDir = true),
            FileEntry(name = "apple.txt", isDir = false),
            FileEntry(name = "beta", isDir = true)
        )

        val sorted = FileListParsing.sortEntries(entries)
        assertEquals("Alpha", sorted[0].name)
        assertTrue(sorted[0].isDir)
        assertEquals("beta", sorted[1].name)
        assertTrue(sorted[1].isDir)
        assertEquals("apple.txt", sorted[2].name)
        assertFalse(sorted[2].isDir)
        assertEquals("zebra.txt", sorted[3].name)
        assertFalse(sorted[3].isDir)
    }

    @Test
    fun `FileMeta version derives size and mtime pair`() {
        val metaWithTime = FileMeta(size = 2048L, mtime = "2026-11-01T10:00:00.000Z")
        assertEquals("2048:2026-11-01T10:00:00.000Z", metaWithTime.version)

        val metaWithoutTime = FileMeta(size = 2048L, mtime = null)
        assertNull(metaWithoutTime.version)
    }

    @Test
    fun `isJsonBody distinguishes text chunk json from raw svg stream`() {
        // 文本类：pi-web 回 {content,nextOffset,...}
        assertTrue(FileListParsing.isJsonBody("application/json", """{"content":"hi"}"""))
        assertTrue(FileListParsing.isJsonBody("", """  {"content":"hi"}"""))

        // SVG：type=read 直接流回原文件，Content-Type 是 image/svg+xml
        val svg = """<svg xmlns="http://www.w3.org/2000/svg"><circle r="4"/></svg>"""
        assertFalse(FileListParsing.isJsonBody("image/svg+xml", svg))
        assertFalse(FileListParsing.isJsonBody("", svg))
        // XML 声明开头的 SVG 同样不能被当成 JSON
        assertFalse(FileListParsing.isJsonBody("image/svg+xml", """<?xml version="1.0"?><svg/>"""))
        assertFalse(FileListParsing.isJsonBody("", ""))
    }

    @Test
    fun `looksBinary sniffs NUL bytes`() {
        assertFalse(FileListParsing.looksBinary("plain text"))
        assertFalse(FileListParsing.looksBinary("<svg/>"))
        assertTrue(FileListParsing.looksBinary("abc\u0000def"))
    }

    @Test
    fun `encodeFilePath accurately encodes paths and strips trailing slashes`() {
        // Windows 盘符根目录：绝不能带尾随斜杠（尾随斜杠会导致反向代理 404）
        assertEquals("D%3A", FileListParsing.encodeFilePath("D:\\"))
        assertEquals("D%3A", FileListParsing.encodeFilePath("D:/"))
        assertEquals("D%3A", FileListParsing.encodeFilePath("D:"))
        assertEquals("C%3A", FileListParsing.encodeFilePath("C:\\"))

        // 子目录与文件
        assertEquals("D%3A/project/src", FileListParsing.encodeFilePath("D:/project/src/"))
        assertEquals("D%3A/project/src", FileListParsing.encodeFilePath("D:\\project\\src"))
        assertEquals("home/user/code", FileListParsing.encodeFilePath("/home/user/code/"))
        assertEquals("home/user/hello%20world.txt", FileListParsing.encodeFilePath("/home/user/hello world.txt"))

        // UNC 网络路径
        assertEquals("%2F%2Fserver/share/dir", FileListParsing.encodeFilePath("//server/share/dir/"))
    }

    /**
     * pi-web 0.22.0 的 `GET /api/file-index/browse`：先判定「这不是一个索引查询，而是点名目录」，
     * 再把返回的 `../x` 条目解成绝对路径。两边都纯字符串，所以能在这里钉死。
     */
    @Test
    fun `path queries are told apart from index queries`() {
        assertTrue(FileListParsing.isOutsideCwdPathQuery("../shared"))
        assertTrue(FileListParsing.isOutsideCwdPathQuery("./src"))
        assertTrue(FileListParsing.isOutsideCwdPathQuery("D:/project"))
        assertTrue(FileListParsing.isOutsideCwdPathQuery("/home/user"))
        assertTrue(FileListParsing.isOutsideCwdPathQuery("src/../lib"))

        assertFalse("普通关键词仍然是索引查询", FileListParsing.isOutsideCwdPathQuery("ChatInput"))
        assertFalse(FileListParsing.isOutsideCwdPathQuery("lib/file-fuzzy.ts"))
        assertFalse(FileListParsing.isOutsideCwdPathQuery(""))
        // `~` 开头的条目无法在手机端还原成绝对路径，故意不接（见函数注释）
        assertFalse(FileListParsing.isOutsideCwdPathQuery("~/Dev"))
    }

    @Test
    fun `relative path queries resolve against the listed directory`() {
        assertEquals("D:/myscript/shared", FileListParsing.resolvePathQuery("D:/myscript/pi-app/server", "../../shared"))
        assertEquals("D:/myscript/pi-app/lib", FileListParsing.resolvePathQuery("D:/myscript/pi-app/src", "../lib"))
        assertEquals("D:/myscript/pi-app/src", FileListParsing.resolvePathQuery("D:/myscript/pi-app/src", "./"))
        assertEquals("/home/user/x", FileListParsing.resolvePathQuery("/home/user", "x"))
    }

    @Test
    fun `absolute path queries ignore the base`() {
        assertEquals("D:/other/place", FileListParsing.resolvePathQuery("D:/repo/sub", "D:/other/place"))
        assertEquals("/var/log", FileListParsing.resolvePathQuery("/home/user", "/var/log"))
    }

    @Test
    fun `parent traversal stops at the root instead of failing`() {
        assertEquals("D:/", FileListParsing.resolvePathQuery("D:/a", ".."))
        assertEquals("/", FileListParsing.resolvePathQuery("/a", ".."))
        // 盘符根必须带尾斜杠，否则它拿不到 isAbsolutePath，拼路径时会变成相对路径
        assertTrue(FileListParsing.isAbsolutePath(FileListParsing.resolvePathQuery("D:/a", "..")))
    }

    @Test
    fun `browse answers are parsed into entries and a truncated flag`() {
        val body = """{"entries":[{"path":"../lib","isDir":true},{"path":"../a.ts","isDir":false},{"bad":1}],"truncated":true}"""

        val listing = FileListParsing.parsePathListing(body)!!

        assertEquals(2, listing.entries.size)
        assertEquals("../lib", listing.entries[0].path)
        assertTrue(listing.entries[0].isDir)
        assertFalse(listing.entries[1].isDir)
        assertTrue(listing.truncated)
        assertNull(FileListParsing.parsePathListing("<html>502</html>"))
    }
}
