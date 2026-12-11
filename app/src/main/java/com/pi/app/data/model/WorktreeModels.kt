package com.pi.app.data.model

import com.google.gson.JsonObject

/**
 * 单个 Git Worktree 检出信息（1:1 对标 pi-web GET /api/worktrees 返回的项）。
 */
data class WorktreeItem(
    val path: String,
    val branch: String?,
    val isCurrent: Boolean = false,
    val isDetached: Boolean = false,
    val isLocked: Boolean = false,
    val isPrunable: Boolean = false,
    val isMain: Boolean = false
)

/**
 * 项目的完整 Worktree 检出集合与 Git 根状态。
 *
 * `isTopLevel` 与 `removedWorktree` 来自 pi-web 0.22.0 的 `GET /api/worktrees`：
 * - `isTopLevel == false`（当前 cwd 是仓库的子目录）：上游返回空的 `worktrees` 与 null 的
 *   `currentWorktreePath`，且 POST/DELETE 一律 403 「Worktrees can only be managed from a
 *   repository or worktree root」——手机上不能再拿子目录去建/删检出；
 * - `removedWorktree == true`：检出已经被移除但目录还立着（中断的删除），同样不能在里面开会话。
 */
data class WorktreesResult(
    val projectRoot: String,
    val projectKey: String,
    val isGit: Boolean = false,
    val isTopLevel: Boolean = false,
    val currentWorktreePath: String? = null,
    val worktrees: List<WorktreeItem> = emptyList(),
    val removedWorktree: Boolean = false
)

object WorktreeResponseParsing {

    fun parse(json: JsonObject): WorktreesResult {
        val projectRoot = json.get("projectRoot")?.takeIf { !it.isJsonNull }?.asString ?: ""
        val projectKey = json.get("projectKey")?.takeIf { !it.isJsonNull }?.asString ?: projectRoot
        val isGit = json.get("isGit")?.takeIf { !it.isJsonNull }?.asBoolean ?: false
        val isTopLevel = json.get("isTopLevel")?.takeIf { !it.isJsonNull }?.asBoolean ?: false
        val removedWorktree = json.get("removedWorktree")?.takeIf { !it.isJsonNull }?.asBoolean ?: false
        val currentPath = json.get("currentWorktreePath")?.takeIf { !it.isJsonNull }?.asString

        val list = mutableListOf<WorktreeItem>()
        json.get("worktrees")?.takeIf { it.isJsonArray }?.asJsonArray?.forEach { el ->
            val obj = el.takeIf { it.isJsonObject }?.asJsonObject ?: return@forEach
            val path = obj.get("path")?.takeIf { !it.isJsonNull }?.asString ?: return@forEach
            val branch = obj.get("branch")?.takeIf { !it.isJsonNull }?.asString
            val isCur = obj.get("isCurrent")?.takeIf { !it.isJsonNull }?.asBoolean ?: false
            val isDet = obj.get("isDetached")?.takeIf { !it.isJsonNull }?.asBoolean ?: false
            val isLoc = obj.get("isLocked")?.takeIf { !it.isJsonNull }?.asBoolean ?: false
            val isPru = obj.get("isPrunable")?.takeIf { !it.isJsonNull }?.asBoolean ?: false
            val isMain = obj.get("isMain")?.takeIf { !it.isJsonNull }?.asBoolean
                ?: (path.equals(projectRoot, ignoreCase = true))

            list.add(
                WorktreeItem(
                    path = path,
                    branch = branch,
                    isCurrent = isCur,
                    isDetached = isDet,
                    isLocked = isLoc,
                    isPrunable = isPru,
                    isMain = isMain
                )
            )
        }

        return WorktreesResult(
            projectRoot = projectRoot,
            projectKey = projectKey,
            isGit = isGit,
            isTopLevel = isTopLevel,
            removedWorktree = removedWorktree,
            currentWorktreePath = currentPath,
            worktrees = list
        )
    }
}

/**
 * 「这份 worktree 状态能不能建/删检出」的判定（纯逻辑，可单测）。
 *
 * pi-web 0.22.0 把写操作收紧到仓库/检出根：`app/api/worktrees/route.ts` 的
 * `checkWorktreeRootAllowed()` 对子目录一律 403，且子目录的 GET 本来就不再返回检出列表。
 * 旧实现拿 `projectRoot` 当 cwd 发请求，子目录下等于把子目录当仓库根，必然被拒。
 * 所以界面在发请求之前就按这里的结果决定要不要露出入口。
 */
object WorktreeManagementPolicy {

    /** 能否创建/移除检出：Git 仓库的顶层（含检出根）才可以，且不能是已移除的检出。 */
    fun canManage(result: WorktreesResult): Boolean = result.isGit && result.isTopLevel && !result.removedWorktree

    /** 不能管理时的原因文案；可以管理时为 null。 */
    fun blockedReason(result: WorktreesResult): String? = when {
        !result.isGit -> null // 「不是 Git 仓库」由打开入口处单独提示
        result.removedWorktree -> "该检出已被移除，请切到仓库中其他目录"
        !result.isTopLevel -> "当前是仓库子目录，检出管理请在仓库根目录进行"
        else -> null
    }
}
