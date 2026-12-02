package cn.yangrq.weixuan.agent.model

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentToolDiscoveryTest {
    @Test
    fun coreSetStaysSmallAndStillCoversTheMainLoop() {
        assertEquals(12, AgentToolDiscovery.CORE_TOOL_NAMES.size)
        assertTrue("tap_element" in AgentToolDiscovery.CORE_TOOL_NAMES)
        assertTrue("observe_screen" in AgentToolDiscovery.CORE_TOOL_NAMES)
        assertTrue("type_text" in AgentToolDiscovery.CORE_TOOL_NAMES)
        assertTrue("tap_area" !in AgentToolDiscovery.CORE_TOOL_NAMES)
    }

    @Test
    fun colloquialChineseQueriesReachTheRightDeviceTools() {
        val all = catalog()
        assertTrue(AgentToolDiscovery.discover("定个早上七点的闹钟", all).names.contains("set_alarm"))
        assertTrue(AgentToolDiscovery.discover("帮我连一下wifi", all).names.contains("wifi_credentials"))
        assertTrue(
            AgentToolDiscovery.discover("把刚才收到的验证码发我", all).names
                .contains("read_sms_code"),
        )
        assertTrue(
            AgentToolDiscovery.discover("把这段文字复制到剪贴板", all).names
                .contains("set_clipboard"),
        )
    }

    @Test
    fun selectForKeepsCoreToolsAndAddsDiscoveryEntry() {
        val selected = AgentToolDiscovery.selectFor(catalog(), emptySet())
        val names = HashSet<String>()
        for (i in 0 until selected.length()) {
            names += selected.optJSONObject(i)?.optJSONObject("function")?.optString("name").orEmpty()
        }
        assertTrue(names.containsAll(AgentToolDiscovery.CORE_TOOL_NAMES))
        assertTrue(names.contains(AgentToolDiscovery.TOOL_NAME))
        assertEquals(AgentToolDiscovery.CORE_TOOL_NAMES.size + 1, names.size)
    }

    private fun catalog(): JSONArray = JSONArray().apply {
        put(tool("get_current_context", "读取当前时间、前台应用、屏幕状态"))
        put(tool("set_alarm", "设置闹钟，指定时间提醒"))
        put(tool("list_alarms", "列出已设置的闹钟"))
        put(tool("wifi_credentials", "查询当前连接的 WiFi 名称与密码"))
        put(tool("network_info", "查看网络连接状态、IP 与信号"))
        put(tool("read_sms_code", "读取最近短信中的验证码"))
        put(tool("set_clipboard", "把文本写入系统剪贴板"))
        put(tool("get_clipboard", "读取系统剪贴板内容"))
        put(tool("tap", "按坐标点击屏幕"))
        put(tool("tap_element", "按 UI 节点 index 点击元素"))
        put(tool("tap_area", "点击矩形区域中心"))
        put(tool("observe_screen", "读取当前屏幕 UI 树"))
        put(tool("type_text", "向当前输入框输入文本"))
        put(tool("press_key", "按返回/主页/最近任务键"))
        put(tool("launch_app", "按包名或应用名启动应用"))
        put(tool("wait_for_text", "等待屏幕上出现指定文本"))
        put(tool("long_press_element", "长按 UI 节点"))
        put(tool("swipe", "按坐标滑动"))
        put(tool("scroll", "按方向滚动"))
        put(tool("terminal", "执行 shell 命令"))
        put(tool("set_volume", "调整媒体音量"))
        put(tool("get_setting", "读取系统设置项"))
        put(tool("set_device_state", "开关 WiFi、蓝牙、飞行模式等"))
        put(tool("search_files", "按名称搜索文件"))
        put(tool("read_image", "读取图片内容"))
    }

    private fun tool(name: String, description: String): JSONObject = JSONObject()
        .put("type", "function")
        .put(
            "function",
            JSONObject()
                .put("name", name)
                .put("description", description),
        )
}
