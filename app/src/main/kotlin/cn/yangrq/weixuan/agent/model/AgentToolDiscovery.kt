package cn.yangrq.weixuan.agent.model

import cn.yangrq.weixuan.config.Prefs
import kotlin.math.ln
import org.json.JSONArray
import org.json.JSONObject

/**
 * 工具按需发现（2026-10-05，借鉴 OkHuman「能力说明按需翻，不常驻 prompt」的思路）。
 *
 * ## 要解决的硬问题
 * 微玄运行时是 **57 个工具**，实测「57 工具 + system + 一句用户话 = **6110 token**」（ctx 只有 6144）。
 * decode 随上下文线性衰减（每 1000 token ≈ −1.4 t/s）⇒ 上下文 6.1k 时只有 **4.2 t/s** ✗，
 * 而首字还要付一次 **≈8.8s** 的全量 prefill ✗。
 *
 * ## 做法：常驻"常用工具"，其余靠 `find_tools` 现查现挂
 * 1. 每一轮只发 **核心常驻集 + 被发现过的工具 + `find_tools` 本身**（约 1.5k token 量级）；
 * 2. 模型发现"手里没有能用的工具"时，调用 `find_tools(query)`；
 * 3. 本模块按关键词在**完整工具集**里检索，把命中工具**登记到 discoveredTools**，
 *    于是下一轮这些工具的**完整 schema** 就出现在工具列表里 —— 模型可以正常结构化调用它们。
 *
 * **能力一个都不少**（任何工具都能通过发现拿到 ✓），只是不再把 57 份说明书一次性塞进每一轮。
 *
 * ## 为什么不是"砍工具白名单"
 * 他们 2026-10-04 实测过：**静态** 12 工具白名单会把工具选对率从 84.6% 打到 50% ✗
 * （被砍掉的正是模型会用对的工具）。本方案的核心集是"兜底"，另外还提供**发现通道**，
 * 因此不存在"想用却没有"的永久损失 —— 代价只是冷门工具多一轮往返（+1~2s）。
 *
 * 由设置开关 [Prefs.Keys.AGENT_TOOL_DISCOVERY] 控制。
 * **2026-10-07 起默认开启**（原默认关闭）：生产实测 decode 4.2 → 14.5 t/s（+245%）、
 * 首字 0.51s、prefill 5140 → 117 token；代价仅冷门工具多 +1~2s 往返。
 * 不开启时 57 个工具常驻 prompt（≈5900 token），简单任务也每轮几秒满载 → 发热。
 */
internal object AgentToolDiscovery {

    /** 目录入口工具名。 */
    const val TOOL_NAME = "find_tools"

    private const val MAX_HITS = 8
    private const val SUMMARY_CHARS = 90

    /**
     * 口语 → 工具名的别名表（2026-12-02）。
     *
     * `find_tools` 原来只按工具名/描述做二元组匹配，"定个闹钟"能命中，
     * 但"早上叫我""来条提醒""连一下无线"这类口语经常落空；一旦落空，
     * 模型就会拿近似工具硬顶（实测选对率会从 84.6% 掉到 50%）。
     * 这里把高频中文口语直接映射到工具名，命中后额外加分。
     */
    private val ALIASES: Map<String, Set<String>> = mapOf(
        "闹钟" to setOf("set_alarm", "list_alarms"),
        "叫我" to setOf("set_alarm"),
        "提醒" to setOf("set_alarm", "set_timer", "search_calendar_events"),
        "定时" to setOf("set_timer", "list_active_timers"),
        "计时" to setOf("set_timer", "list_active_timers"),
        "倒计时" to setOf("set_timer", "list_active_timers"),
        "通知" to setOf("recent_notifications", "search_notification_history", "open_system_panel"),
        "短信" to setOf("read_sms_code", "search_messages"),
        "验证码" to setOf("read_sms_code", "recent_notifications"),
        "音量" to setOf("set_volume", "media_control"),
        "亮度" to setOf("set_setting"),
        "蓝牙" to setOf("set_device_state", "get_setting"),
        "wifi" to setOf("wifi_credentials", "network_info", "set_device_state"),
        "无线" to setOf("wifi_credentials", "network_info", "set_device_state"),
        "网络" to setOf("network_info", "wifi_credentials"),
        "设置" to setOf("get_setting", "set_setting"),
        "剪贴板" to setOf("set_clipboard", "get_clipboard", "search_clipboard_history"),
        "复制" to setOf("set_clipboard"),
        "粘贴" to setOf("paste_text", "set_clipboard"),
        "文件" to setOf("search_files", "read_file", "write_file", "list_directory"),
        "下载" to setOf("search_downloads", "list_directory"),
        "浏览器" to setOf("browser_use", "open_uri"),
        "网页" to setOf("browser_use", "open_uri"),
        "技能" to setOf("skills_list", "skills_read", "skills_list_curated"),
        "记忆" to setOf("memory_get", "memory_write"),
        "图片" to setOf("generate_image", "read_image", "search_media", "search_qq_chat_images", "search_wechat_chat_images"),
        "照片" to setOf("generate_image", "search_media", "read_image"),
        // 出图是「创造」而不是「查找」，中文口语几乎不会说 generate_image，必须显式映射。
        "生图" to setOf("generate_image"),
        "画图" to setOf("generate_image"),
        "绘图" to setOf("generate_image"),
        "插画" to setOf("generate_image"),
        "壁纸" to setOf("generate_image"),
        "配图" to setOf("generate_image"),
        "位置" to setOf("get_current_location", "search_saved_places"),
        "导航" to setOf("get_current_location", "open_uri"),
        "联系人" to setOf("search_contacts"),
        "日历" to setOf("search_calendar_events"),
        "日程" to setOf("search_calendar_events"),
        "订单" to setOf("search_personal_orders"),
        "健康" to setOf("get_health_summary"),
        "录音" to setOf("search_recordings", "search_coloros_recordings", "search_recording_summaries"),
        "通话" to setOf("search_call_history"),
        "日志" to setOf("get_logcat"),
        "内存" to setOf("top_memory_apps", "device_status"),
        "存储" to setOf("top_storage_apps", "search_files"),
        "应用" to setOf("app_state_control", "search_apps", "recent_app_activity"),
        "卸载" to setOf("app_state_control"),
        "安装" to setOf("app_state_control", "skills_install_from_github"),
        "状态" to setOf("device_status", "get_device_environment"),
        "飞行" to setOf("set_device_state"),
        "热点" to setOf("set_device_state"),
        "锁屏" to setOf("set_device_state"),
        "截图" to setOf("observe_screen", "read_image"),
        "返回" to setOf("press_key"),
        "主页" to setOf("press_key"),
        "最近任务" to setOf("press_key"),
    )

    /**
     * 核心常驻工具（2026-12-02 从 16 收到 12）。
     *
     * 只保留"看一眼屏幕 → 点/滑/输 → 开应用 → 验证"这条最短主链路。
     * 注意：**不是**简单砍白名单。2026-10-04 的静态 12 工具实验把选对率从 84.6% 打到 50%，
     * 所以这里砍掉的 `tap_area / wait / long_press / search_apps / read_file` 全部仍在
     * `find_tools` 的检索范围内，模型需要时会自动挂回来；前提是检索质量足够好（见 [discover]）。
     */
    val CORE_TOOL_NAMES: Set<String> = setOf(
        "get_current_context",
        "observe_screen",
        "tap",
        "tap_element",
        "scroll",
        "type_text",
        "press_key",
        "launch_app",
        "wait_for_text",
        "long_press_element",
        "swipe",
        "terminal",
        // 2026-12-03：端侧出图是明确的产品能力（模型市场已有生图分区），
        // 4B 在发现模式下不会自己想到去 find_tools 找"画图"，导致直接回复"我无法生成"。
        // 常驻一份 schema（约 200 token）比多一次往返更划算。
        "generate_image",
    )

    fun isEnabled(): Boolean = Prefs.isEnabled(Prefs.Keys.AGENT_TOOL_DISCOVERY)

    // ── 能力工具预挂载（2026-12-12，借鉴 PalmClaw「device tools 优先于 GUI」）──
    // PalmClaw 实测：同一任务走系统 API 平均 2.8 步，走界面 94.3 步。
    // 对 4B 来说，步数就是成功率——1 步的任务能做对，6 步的任务做不对。
    // 但核心集只有 13 个工具，set_device_state / set_alarm 这些都在 find_tools 后面，
    // 模型看到「优先用能力工具」的规则却摸不到工具，只能多花一轮去查（+3.4s prefill）。
    // 这里在 run 开始时按任务关键词**直接把工具挂上**，规则与可用性对齐，零额外往返。
    private const val MAX_PREFETCH = 3

    /** 只预挂载设备/数据类工具；GUI 动作本来就在核心集里，不需要预挂。 */
    private val PREFETCH_RULES: List<Pair<String, Set<String>>> = listOf(
        "飞行模式" to setOf("set_device_state"),
        "wifi" to setOf("set_device_state", "network_info"),
        "无线" to setOf("set_device_state", "network_info"),
        "蓝牙" to setOf("set_device_state"),
        "热点" to setOf("set_device_state"),
        "勿扰" to setOf("set_device_state"),
        "锁屏" to setOf("set_device_state"),
        "免打扰" to setOf("set_device_state"),
        "亮度" to setOf("set_setting"),
        "音量" to setOf("set_volume", "media_control"),
        "下一首" to setOf("media_control"),
        "上一首" to setOf("media_control"),
        "播放" to setOf("media_control"),
        "暂停" to setOf("media_control"),
        "闹钟" to setOf("set_alarm"),
        "提醒" to setOf("set_alarm"),
        "倒计时" to setOf("set_timer"),
        "计时" to setOf("set_timer"),
        "定时" to setOf("set_timer"),
        "验证码" to setOf("read_sms_code"),
        "短信" to setOf("search_messages", "read_sms_code"),
        "联系人" to setOf("search_contacts"),
        "通话记录" to setOf("search_call_history"),
        "日程" to setOf("search_calendar_events"),
        "会议" to setOf("search_calendar_events"),
        "日历" to setOf("search_calendar_events"),
        "电量" to setOf("device_status"),
        "电池" to setOf("device_status"),
        "剩余空间" to setOf("top_storage_apps", "device_status"),
        "存储" to setOf("top_storage_apps", "device_status"),
        "内存" to setOf("top_memory_apps", "device_status"),
        "网络" to setOf("network_info"),
        "ip" to setOf("network_info"),
        "位置" to setOf("get_current_location", "search_saved_places"),
        "订单" to setOf("search_personal_orders"),
        "快递" to setOf("search_personal_orders"),
        "剪贴板" to setOf("set_clipboard", "get_clipboard"),
        "复制" to setOf("set_clipboard"),
        "粘贴" to setOf("paste_text", "get_clipboard"),
        "卸载" to setOf("app_state_control"),
        "安装" to setOf("app_state_control"),
        "通知" to setOf("recent_notifications"),
    ).sortedByDescending { it.first.length }

    /**
     * 按任务文本推断这一轮可能要用的能力工具，直接并入 discovered。
     * 只做「一看就知道该用哪个 API」的确定性匹配；判不准就返回空，让模型自己 find_tools。
     * 上限 [MAX_PREFETCH] 个：每多挂一个 schema 约 120 token，命中率不够就不划算。
     */
    fun prefetchFor(prompt: String): Set<String> {
        if (prompt.isBlank()) return emptySet()
        val text = prompt.lowercase()
        val out = LinkedHashSet<String>()
        for ((keyword, names) in PREFETCH_RULES) {
            if (keyword in text) out += names
            if (out.size >= MAX_PREFETCH) break
        }
        return if (out.size <= MAX_PREFETCH) out else out.take(MAX_PREFETCH).toSet()
    }

    /** `find_tools` 自身的 schema（参数只有一个 query）。 */
    fun schema(): JSONObject = JSONObject()
        .put("type", "function")
        .put(
            "function",
            JSONObject()
                .put("name", TOOL_NAME)
                .put(
                    "description",
                    "按关键词查找工具。默认只加载常用工具；当你要做的事在当前工具列表里找不到对应工具时，" +
                        "先用本工具查询（例如「闹钟」「通知」「系统设置」「技能」「浏览器」「记忆」「文件写入」）。" +
                        "命中工具会在下一轮出现在工具列表里，然后按正常方式调用它们。query 可用中文口语或英文关键词。"
                )
                .put(
                    "parameters",
                    JSONObject()
                        .put("type", "object")
                        .put(
                            "properties",
                            JSONObject().put(
                                "query",
                                JSONObject()
                                    .put("type", "string")
                                    .put("description", "要查找的能力关键词，例如「音量」「短信验证码」「安装技能」。")
                            )
                        )
                        .put("required", JSONArray().put("query"))
                )
        )

    /**
     * 本轮实际下发的工具集：`核心集 ∪ 已发现 ∪ find_tools`。
     * 保持与 [all] 相同的顺序（确定性），这样工具块的文本稳定 → KV 前缀不容易作废。
     */
    fun selectFor(all: JSONArray, discovered: Set<String>): JSONArray {
        val out = JSONArray()
        for (i in 0 until all.length()) {
            val item = all.optJSONObject(i) ?: continue
            val name = item.optJSONObject("function")?.optString("name") ?: continue
            if (name in CORE_TOOL_NAMES || name in discovered) out.put(item)
        }
        out.put(schema())
        return out
    }

    /** 发现结果。 */
    data class Discovery(val names: Set<String>, val content: String)

    private data class Doc(
        val name: String,
        val desc: String,
        val haystack: String,
        val tokens: Set<String>,
    )

    /**
     * 在**完整工具集**里检索。命中工具的名字会被登记（由调用方并入 discoveredTools），
     * 文本结果直接作为 `find_tools` 的工具结果回给模型。
     */
    fun discover(query: String, all: JSONArray): Discovery {
        val rawQuery = query.trim().lowercase()
        if (rawQuery.isEmpty()) {
            return Discovery(emptySet(), noMatchContent(query))
        }
        val tokens = tokenize(rawQuery)
        // 先把所有工具展开成检索文档，算一遍 IDF：越少见的词权重越高，
        // 避免 "open / get / tool" 这类高频词把真正相关的工具挤掉。
        val docs = ArrayList<Doc>(all.length())
        for (i in 0 until all.length()) {
            val fn = all.optJSONObject(i)?.optJSONObject("function") ?: continue
            val name = fn.optString("name")
            if (name.isEmpty() || name == TOOL_NAME) continue
            val description = fn.optString("description")
            val haystack = (name + " " + description).lowercase()
            docs += Doc(name, description, haystack, tokenize(haystack).toSet())
        }
        if (docs.isEmpty()) return Discovery(emptySet(), noMatchContent(query))

        val df = HashMap<String, Int>()
        for (doc in docs) {
            for (token in doc.tokens) df[token] = (df[token] ?: 0) + 1
        }
        val total = docs.size.toDouble()
        fun idf(token: String): Double = 1.0 + ln((total + 1.0) / ((df[token] ?: 0) + 1.0))

        val scored = ArrayList<Triple<Double, String, String>>()
        for (doc in docs) {
            val lowerName = doc.name.lowercase()
            val nameTokens = tokenize(lowerName).toSet()
            var score = 0.0
            for (token in tokens) {
                if (token.isEmpty()) continue
                when {
                    lowerName == token -> score += 8.0
                    token in nameTokens -> score += 6.0 * idf(token)
                    token in doc.tokens -> score += 2.0 * idf(token)
                }
            }
            // 整句出现在名字/描述里，额外加分（例如 "read_sms_code" 命中 "sms code"）。
            if (rawQuery.length >= 2 && doc.haystack.contains(rawQuery)) score += 4.0
            // 口语别名：命中一个就加 7 分，足够把冷门但正确的工具顶上来。
            for ((alias, names) in ALIASES) {
                if (alias in rawQuery && doc.name in names) score += 7.0
            }
            if (score > 0.0) {
                scored += Triple(score, doc.name, doc.desc.replace('\n', ' ').take(SUMMARY_CHARS))
            }
        }
        val hits = scored.sortedWith(compareByDescending<Triple<Double, String, String>> { it.first }
            .thenBy { it.second })
            .take(MAX_HITS)
        val matched = JSONArray()
        val names = LinkedHashSet<String>()
        for ((_, name, summary) in hits) {
            names += name
            matched.put(JSONObject().put("tool", name).put("desc", summary))
        }
        val content = JSONObject()
            .put("ok", true)
            .put("query", query)
            .put("matched_count", hits.size)
            .put("matched", matched)
            .put(
                "note",
                if (hits.isEmpty()) {
                    "没有匹配的工具。请换关键词，或直接用现有工具完成任务；确实做不到就说明缺什么能力。"
                } else {
                    "这些工具的完整定义已在下一轮工具列表中，直接按正常方式调用即可。"
                }
            )
            .toString()
        return Discovery(names, content)
    }

    private fun noMatchContent(query: String): String = JSONObject()
        .put("ok", true)
        .put("query", query)
        .put("matched_count", 0)
        .put("matched", JSONArray())
        .put("note", "查询为空。请用一个中文或英文能力关键词重试。")
        .toString()

    /**
     * 极简分词：抽 ASCII 词（≥2 字符）+ 中文二元组。
     * 不引入分词器依赖，够用且零成本；宁可多召回（多召回只多花一点 prompt，不漏工具）。
     */
    private fun tokenize(query: String): List<String> {
        val text = query.trim().lowercase()
        if (text.isEmpty()) return emptyList()
        val tokens = LinkedHashSet<String>()
        Regex("[a-z0-9_]{2,}").findAll(text).forEach { tokens += it.value }
        val cjk = text.filter { it.code in 0x4E00..0x9FFF }
        for (i in 0 until cjk.length - 1) tokens += cjk.substring(i, i + 2)
        if (cjk.length == 1) tokens += cjk
        return tokens.toList()
    }
}
