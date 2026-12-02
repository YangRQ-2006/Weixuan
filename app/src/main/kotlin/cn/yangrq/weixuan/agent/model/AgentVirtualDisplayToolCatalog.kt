package cn.yangrq.weixuan.agent.model

import org.json.JSONArray
import org.json.JSONObject

/**
 * 后台虚拟屏工具（实验特性，需要 Root）。
 *
 * 只暴露一个 `virtual_display` 工具、用 action 区分动作：小模型在「一个工具 + 枚举」上的
 * 选择成本远低于六七个并列工具，也和 type_text 合并的思路一致。
 */
internal object AgentVirtualDisplayToolCatalog {
    fun appendTo(tools: JSONArray) {
        tools.put(
            AgentToolSchema.function(
                name = "virtual_display",
                description = "后台虚拟屏：把 App 拉到用户看不见的屏幕上运行，主屏仍可正常使用。" +
                    "action=start 创建（默认 720x1280/320dpi），launch 拉起 App，observe 抓当前画面" +
                    "（返回 screenshot_path，需要看时用 read_image），tap/swipe/text/key 按虚拟屏像素坐标操作，" +
                    "stop 释放。虚拟屏常驻会持续耗电，任务结束务必 stop；部分 App 不支持多显示，可能仍落到主屏。",
                parameters = JSONObject()
                    .put("type", "object")
                    .put(
                        "properties",
                        JSONObject()
                            .put(
                                "action",
                                JSONObject()
                                    .put("type", "string")
                                    .put("enum", JSONArray()
                                        .put("start")
                                        .put("launch")
                                        .put("observe")
                                        .put("tap")
                                        .put("swipe")
                                        .put("text")
                                        .put("key")
                                        .put("stop"))
                                    .put("description", "要执行的动作。")
                            )
                            .put("package", JSONObject().put("type", "string")
                                .put("description", "launch 时的包名，例如 com.android.settings。"))
                            .put("component", JSONObject().put("type", "string")
                                .put("description", "launch 时可选的完整组件名；已知入口时优先用它。"))
                            .put("width", JSONObject().put("type", "integer")
                                .put("description", "start 时虚拟屏宽度，400-1440，默认 720。"))
                            .put("height", JSONObject().put("type", "integer")
                                .put("description", "start 时虚拟屏高度，600-2560，默认 1280。"))
                            .put("dpi", JSONObject().put("type", "integer")
                                .put("description", "start 时密度，120-640，默认 320。"))
                            .put("x", JSONObject().put("type", "integer").put("description", "tap 的横坐标。"))
                            .put("y", JSONObject().put("type", "integer").put("description", "tap 的纵坐标。"))
                            .put("x1", JSONObject().put("type", "integer").put("description", "swipe 起点横坐标。"))
                            .put("y1", JSONObject().put("type", "integer").put("description", "swipe 起点纵坐标。"))
                            .put("x2", JSONObject().put("type", "integer").put("description", "swipe 终点横坐标。"))
                            .put("y2", JSONObject().put("type", "integer").put("description", "swipe 终点纵坐标。"))
                            .put("duration_ms", JSONObject().put("type", "integer")
                                .put("description", "swipe 持续时间，80-3000，默认 300。"))
                            .put("text", JSONObject().put("type", "string")
                                .put("description", "text 时要注入的文本，最多 400 字符。"))
                            .put("key", JSONObject().put("type", "string")
                                .put("description", "key 时的按键名，例如 BACK、HOME、ENTER。"))
                    )
                    .put("required", JSONArray().put("action"))
            )
        )
    }
}
