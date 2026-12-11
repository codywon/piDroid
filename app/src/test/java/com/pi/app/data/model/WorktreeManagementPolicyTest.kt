package com.pi.app.data.model

import com.google.gson.JsonParser
import org.junit.Assert
import org.junit.Test

/**
 * `GET /api/worktrees` 的新字段与写操作门禁。
 *
 * pi-web 0.22.0 把检出管理收紧到仓库/检出根：子目录的 GET 返回空 `worktrees` 与
 * `currentWorktreePath: null`，POST/DELETE 一律 403；`removedWorktree` 标记「检出已移除但目录还在」。
 * 客户端如果继续拿子目录当仓库根去建检出，只会拿到 403。
 */
class WorktreeManagementPolicyTest {

    @Test
    fun `removedWorktree flag is parsed`() {
        val json = JsonParser.parseString(
            """{"projectRoot":"D:/repo","projectKey":"d:/repo","isGit":true,"isTopLevel":true,
               "currentWorktreePath":"D:/repo","worktrees":[],"removedWorktree":true}"""
        ).asJsonObject

        val result = WorktreeResponseParsing.parse(json)

        Assert.assertTrue(result.removedWorktree)
    }

    @Test
    fun `missing removedWorktree field defaults to false`() {
        val json = JsonParser.parseString(
            """{"projectRoot":"D:/repo","isGit":true,"isTopLevel":true,"worktrees":[]}"""
        ).asJsonObject

        Assert.assertFalse(WorktreeResponseParsing.parse(json).removedWorktree)
    }

    @Test
    fun `repo root may manage worktrees`() {
        val result = WorktreesResult(projectRoot = "D:/repo", projectKey = "d:/repo", isGit = true, isTopLevel = true)

        Assert.assertTrue(WorktreeManagementPolicy.canManage(result))
        Assert.assertNull(WorktreeManagementPolicy.blockedReason(result))
    }

    @Test
    fun `subdirectory may not manage worktrees`() {
        val result = WorktreesResult(projectRoot = "D:/repo/sub", projectKey = "d:/repo/sub", isGit = true, isTopLevel = false)

        Assert.assertFalse(WorktreeManagementPolicy.canManage(result))
        Assert.assertEquals("当前是仓库子目录，检出管理请在仓库根目录进行", WorktreeManagementPolicy.blockedReason(result))
    }

    @Test
    fun `removed worktree is called out before the subdirectory rule`() {
        val result = WorktreesResult(
            projectRoot = "D:/repo",
            projectKey = "d:/repo",
            isGit = true,
            isTopLevel = true,
            removedWorktree = true
        )

        Assert.assertFalse(WorktreeManagementPolicy.canManage(result))
        Assert.assertEquals("该检出已被移除，请切到仓库中其他目录", WorktreeManagementPolicy.blockedReason(result))
    }

    @Test
    fun `non git folder keeps the separate not-a-repo hint`() {
        val result = WorktreesResult(projectRoot = "D:/plain", projectKey = "d:/plain", isGit = false)

        Assert.assertFalse(WorktreeManagementPolicy.canManage(result))
        Assert.assertNull("「不是 Git 仓库」由打开入口处单独提示", WorktreeManagementPolicy.blockedReason(result))
    }

    @Test
    fun `worktree entries still parse from a repo answer`() {
        val json = JsonParser.parseString(
            """{"projectRoot":"D:/repo","projectKey":"d:/repo","isGit":true,"isTopLevel":true,
               "currentWorktreePath":"D:/repo",
               "worktrees":[{"path":"D:/repo","branch":"main","isMain":true,"isCurrent":true},
                            {"path":"D:/repo-wt/feat","branch":"feat/x","isCurrent":false}]}"""
        ).asJsonObject

        val result = WorktreeResponseParsing.parse(json)

        Assert.assertTrue(WorktreeManagementPolicy.canManage(result))
        Assert.assertEquals(2, result.worktrees.size)
        Assert.assertEquals("feat/x", result.worktrees[1].branch)
        Assert.assertTrue(result.worktrees[0].isCurrent)
    }
}
