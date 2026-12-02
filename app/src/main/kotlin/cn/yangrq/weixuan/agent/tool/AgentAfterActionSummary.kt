package cn.yangrq.weixuan.agent.tool

import cn.yangrq.weixuan.agent.device.RootShellDeviceController.ElementObservation
import cn.yangrq.weixuan.agent.device.RootShellDeviceController.UiNode
import org.json.JSONArray
import org.json.JSONObject

/**
 * 动作后观察的模型投影：先给结论（界面是否变化、是否切换应用或窗口），再给**变化节点**。
 * 变化判定只比较节点的可见语义（文本、描述、类名、view_id、位置、选中/勾选状态），
 * 不依赖时间戳或动画帧。
 *
 * 移植自上游 Eta `5e6858c5a feat(gui): 成功的 GUI 动作附带动作后的新界面`（2026-10-07）。
 * 本地 4B 模型每多一轮 observe_screen 就多一次全量 prefill（实测 ctx 4.8k 时约十余秒），
 * 动作后直接附带新界面能把「点一下 → 再观察 → 再点」压成「点一下（附带结果）」一轮。
 *
 * 2026-12-02 进一步瘦身：不再每次附全量 `ui_nodes`，只给**变化节点** + 一张
 * 「当前 index → 短标签」的 `actionable` 速查表。未变化的节点沿用上一屏 index，
 * 模型不需要重新读整棵树；界面没变时连节点列表都不给（直接提示"沿用上一屏"）。
 */
internal object AgentAfterActionSummary {
    private const val MAX_CHANGED_NODES = 20
    private const val MAX_REMOVED_NODES = 8
    private const val MAX_ACTIONABLE_NODES = 30
    private const val LABEL_CHARS = 24
    /** 单个变化节点的文本上限：长文章/聊天正文可能上千字，不能整段塞进每步请求。 */
    private const val MAX_FIELD_CHARS = 120

    fun build(before: ElementObservation?, after: ElementObservation): JSONObject {
        val beforeNodes = before?.nodes.orEmpty()
        val beforeBySignature = beforeNodes.associateBy { signature(it) }
        val afterSignatures = HashSet<String>(after.nodes.size)
        val changed = ArrayList<UiNode>()
        for (node in after.nodes) {
            val sig = signature(node)
            afterSignatures += sig
            // 上一屏不存在同签名节点 → 新增；存在但状态字段变了 → 由签名差异覆盖。
            if (before == null || beforeBySignature[sig] == null) changed += node
        }
        val removed = if (before == null) {
            emptyList()
        } else {
            beforeNodes.filter { signature(it) !in afterSignatures }
        }
        val packageChanged = before != null && before.packageName != after.packageName
        val windowChanged = before != null && before.windowId != after.windowId
        val screenChanged = before == null || changed.isNotEmpty() || removed.isNotEmpty() ||
            packageChanged || windowChanged

        val changedJson = JSONArray()
        changed.take(MAX_CHANGED_NODES).forEach { changedJson.put(it.compactJson()) }

        val actionable = JSONArray()
        if (screenChanged) {
            after.nodes
                .asSequence()
                .filter { it.isActionable() }
                .take(MAX_ACTIONABLE_NODES)
                .forEach { actionable.put("${it.index}:${it.shortLabel()}") }
        }

        val removedJson = JSONArray()
        removed.take(MAX_REMOVED_NODES).forEach { removedJson.put("${it.index}:${it.shortLabel()}") }

        return JSONObject()
            .put("observation_id", after.id)
            .put("package", after.packageName)
            .put("screen_changed", screenChanged)
            .put("package_changed", packageChanged)
            .put("window_changed", windowChanged)
            .put("ui_tree_truncated", after.truncated)
            .put("node_count", after.nodes.size)
            .put("changed_count", changed.size)
            .apply {
                if (changed.isNotEmpty()) put("ui_nodes", changedJson)
                if (removed.isNotEmpty()) put("removed_nodes", removedJson)
                if (actionable.length() > 0) put("actionable", actionable)
            }
            .put(
                "note",
                if (!screenChanged) {
                    "界面没有可见变化，动作可能未生效；沿用上一屏的 index 换目标或方式，不要原样重复。"
                } else {
                    "screen_changed=true。ui_nodes 只列变化节点（最多 $MAX_CHANGED_NODES 个）；" +
                        "未列出的节点沿用上一屏 index；actionable 是当前屏可交互/有文本节点的 " +
                        "index:短标签 速查（最多 $MAX_ACTIONABLE_NODES 个），tap_element 直接用这些 index。"
                },
            )
    }

    /**
     * 节点签名：类名 + view_id + 文本/描述 + 位置 + 关键状态。
     * 勾选/选中/可用/焦点变化也算"变化"，否则复选框切换会被误判成"没反应"。
     */
    private fun signature(node: UiNode): String = buildString {
        append(node.className).append('|')
        append(node.viewId).append('|')
        append(node.text).append('|')
        append(node.desc).append('|')
        append(node.bounds.toShortString()).append('|')
        append(node.enabled).append('|')
        append(node.checked).append('|')
        append(node.selected).append('|')
        append(node.focused)
    }

    private fun UiNode.isActionable(): Boolean =
        clickable || longClickable || scrollable || editable ||
            text.isNotBlank() || desc.isNotBlank() || hint.isNotBlank()

    /** 短标签：优先文本，其次描述/提示，最后退回 view_id / 类名；截断到 24 字符。 */
    private fun UiNode.shortLabel(): String {
        val raw = when {
            text.isNotBlank() -> text
            desc.isNotBlank() -> desc
            hint.isNotBlank() -> hint
            viewId.isNotBlank() -> viewId.substringAfterLast('/')
            else -> className.substringAfterLast('.')
        }
        return raw.replace('\n', ' ').trim().take(LABEL_CHARS)
    }

    /** 精简字段：省略默认值为 false 的布尔与包名，降低每步附带观察的 token 开销。 */
    private fun UiNode.compactJson(): JSONObject = JSONObject()
        .put("index", index)
        .apply {
            if (text.isNotBlank()) put("text", text.take(MAX_FIELD_CHARS))
            if (desc.isNotBlank()) put("desc", desc.take(MAX_FIELD_CHARS))
            put("class", className.substringAfterLast('.'))
            if (viewId.isNotBlank()) put("view_id", viewId.substringAfterLast('/'))
            put("center", JSONObject().put("x", centerX).put("y", centerY))
            if (clickable) put("clickable", true)
            if (longClickable) put("long_clickable", true)
            if (scrollable) put("scrollable", true)
            if (editable) put("editable", true)
            if (focused) put("focused", true)
            if (password) put("password", true)
            if (!enabled) put("enabled", false)
            checked?.let { put("checked", it) }
            if (selected) put("selected", true)
            if (hint.isNotBlank()) put("hint", hint.take(MAX_FIELD_CHARS))
        }
}
