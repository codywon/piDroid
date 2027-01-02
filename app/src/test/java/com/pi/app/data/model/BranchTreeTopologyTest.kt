package com.pi.app.data.model

import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BranchTreeTopologyTest {

    @Test
    fun `parseTreeJson parses nested tree with branchPreview and compression`() {
        val jsonStr = """
            [
              {
                "entry": { "id": "root-1", "type": "message", "timestamp": "2026-10-31T08:00:00Z" },
                "compressedEntryIds": ["c1", "c2"],
                "branchPreview": { "role": "user", "text": "Root prompt" },
                "children": [
                  {
                    "entry": { "id": "child-abandoned", "parentId": "root-1", "type": "message" },
                    "branchPreview": { "role": "user", "text": "Plan A" },
                    "children": []
                  },
                  {
                    "entry": { "id": "child-active", "parentId": "root-1", "type": "message" },
                    "branchPreview": { "role": "user", "text": "Plan B" },
                    "children": []
                  }
                ]
              }
            ]
        """.trimIndent()

        val jsonArr = JsonParser.parseString(jsonStr).asJsonArray
        val tree = BranchTreeTopology.parseTreeJson(jsonArr)

        assertEquals(1, tree.size)
        val root = tree[0]
        assertEquals("root-1", root.id)
        assertEquals(2, root.compressedCount)
        assertEquals("Root prompt", root.previewText)
        assertEquals(2, root.children.size)
        assertEquals("child-abandoned", root.children[0].id)
        assertEquals("child-active", root.children[1].id)
    }

    @Test
    fun `buildActivePathIds identifies active branches and leaves correctly`() {
        val child1 = BranchTreeNode(id = "c1", previewText = "Fork 1")
        val child2 = BranchTreeNode(id = "c2", previewText = "Fork 2")
        val root = BranchTreeNode(id = "r", children = listOf(child1, child2))

        val activeIds = BranchTreeTopology.buildActivePathIds(listOf(root), "c2")
        assertTrue(activeIds.contains("r"))
        assertTrue(activeIds.contains("c2"))
        assertFalse(activeIds.contains("c1"))
    }

    @Test
    fun `flattenTree marks isCurrentLeaf and branch depth`() {
        val leaf = BranchTreeNode(id = "leaf", previewText = "Active Leaf")
        val root = BranchTreeNode(id = "root", children = listOf(leaf))

        val rows = BranchTreeTopology.flattenTree(listOf(root), "leaf")
        assertEquals(2, rows.size)

        assertEquals("root", rows[0].node.id)
        assertEquals(0, rows[0].depth)
        assertTrue(rows[0].isActivePath)
        assertFalse(rows[0].isCurrentLeaf)

        assertEquals("leaf", rows[1].node.id)
        assertEquals(1, rows[1].depth)
        assertTrue(rows[1].isActivePath)
        assertTrue(rows[1].isCurrentLeaf)
    }

    @Test
    fun `flattenTree computes parentLines correctly for nested children`() {
        val leaf1 = BranchTreeNode(id = "leaf1", previewText = "Leaf 1")
        val leaf2 = BranchTreeNode(id = "leaf2", previewText = "Leaf 2")
        val branch1 = BranchTreeNode(id = "b1", children = listOf(leaf1), previewText = "Branch 1")
        val branch2 = BranchTreeNode(id = "b2", children = listOf(leaf2), previewText = "Branch 2")
        val root = BranchTreeNode(id = "root", children = listOf(branch1, branch2))

        val rows = BranchTreeTopology.flattenTree(listOf(root), "leaf2")
        assertEquals(5, rows.size)
        // root: depth 0, parentLines empty
        assertEquals(emptyList<Boolean>(), rows[0].parentLines)
        // b1: depth 1, parentLines empty, isLastChild = false
        assertEquals(emptyList<Boolean>(), rows[1].parentLines)
        assertFalse(rows[1].isLastChild)
        // leaf1: depth 2, parentLines = [true] (b1 was not last of depth 1)
        assertEquals(listOf(true), rows[2].parentLines)
        // b2: depth 1, parentLines empty, isLastChild = true
        assertEquals(emptyList<Boolean>(), rows[3].parentLines)
        assertTrue(rows[3].isLastChild)
        // leaf2: depth 2, parentLines = [false] (b2 was last of depth 1)
        assertEquals(listOf(false), rows[4].parentLines)
    }

    @Test
    fun `parseTreeJson ignores JsonNull branchPreview and entry without throwing`() {
        val jsonStr = """
            [
              {
                "entry": { "id": "root-1", "type": "message", "timestamp": "2026-10-31T08:00:00Z" },
                "branchPreview": null,
                "children": [
                  { "entry": null, "branchPreview": null, "children": [] }
                ]
              }
            ]
        """.trimIndent()

        val jsonArr = JsonParser.parseString(jsonStr).asJsonArray
        val tree = BranchTreeTopology.parseTreeJson(jsonArr)
        assertEquals(1, tree.size)
        assertEquals("root-1", tree[0].id)
        assertEquals("", tree[0].previewText)
        assertEquals(0, tree[0].children.size)
    }

    /**
     * pi-web 0.27.0：`tree=summary` 只在 `compressedEntryIds` 里保留叶子与带标签的条目，
     * 折叠总数改由 `compressedCount` 给出；解析时必须优先采用它。
     */
    @Test
    fun `parseTreeJson prefers server compressedCount over the kept entry ids`() {
        val jsonStr = """
            [
              {
                "entry": { "id": "root-1", "type": "message", "timestamp": "2026-12-31T08:00:00Z" },
                "compressedEntryIds": ["leaf-42"],
                "compressedCount": 42,
                "children": []
              }
            ]
        """.trimIndent()

        val tree = BranchTreeTopology.parseTreeJson(JsonParser.parseString(jsonStr).asJsonArray)

        assertEquals(1, tree.size)
        assertEquals(42, tree[0].compressedCount)
        assertEquals(listOf("leaf-42"), tree[0].compressedEntryIds)
    }

    /**
     * 0.27.0 的 `compressedEntryIds` 过滤后叶子不一定排在最后，活跃路径/当前叶子要用包含判断。
     */
    @Test
    fun `flattenTree still marks the active leaf when it is not the last kept compressed id`() {
        val node = BranchTreeNode(
            id = "root",
            compressedEntryIds = listOf("leaf", "labeled-entry"),
            compressedCount = 42
        )

        val rows = BranchTreeTopology.flattenTree(listOf(node), "leaf")

        assertEquals(1, rows.size)
        assertTrue(rows[0].isActivePath)
        assertTrue(rows[0].isCurrentLeaf)
    }
}
