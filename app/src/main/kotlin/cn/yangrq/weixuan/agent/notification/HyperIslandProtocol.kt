package cn.yangrq.weixuan.agent.notification

import android.content.Context
import android.content.Intent
import org.json.JSONObject

/**
 * 小米超级岛（HyperIsland）投放协议。
 *
 * 协议来自本机 HyperOS 4.0 的真实通知转储：SystemUI 的 `hyperisland_dispatcher` 渠道 +
 * `miui.focus.param` extras（`param_v2.protocol=3`，business=`hyper_island_dispatch`）。
 * 官方没有公开文档，字段含义以抓包样本为准，未知字段保持与样本一致的默认值。
 *
 * 投放必须由 SystemUI 进程发起（pkg=com.android.systemui），否则会因白名单被丢弃，
 * 所以这里只负责把参数发给 [HyperIslandBridge]，由模块在 SystemUI 侧构造通知。
 */
internal object HyperIslandProtocol {

    const val ACTION_PUBLISH = "cn.yangrq.weixuan.action.ISLAND_PUBLISH"
    const val ACTION_DISMISS = "cn.yangrq.weixuan.action.ISLAND_DISMISS"

    /** 复用模块已有的 signature 权限：只有持有该权限的进程（即微玄自身）能触发投放。 */
    const val PERMISSION = "cn.yangrq.weixuan.permission.CONTROL_ACCESSIBILITY_PROTECTION"

    const val EXTRA_PARAM = "miui.focus.param"

    /** SystemUI 包名：岛只能由系统身份投递，广播必须定向到这里。 */
    const val SYSTEM_UI_PACKAGE = "com.android.systemui"

    private const val ICON_KEY = "miui.focus.pic_key_island_icon"
    private const val FOCUS_ICON_KEY = "miui.focus.pic_key_focus_icon"
    private const val AOD_PIC_KEY = "miui.focus.pic_aod"

    /**
     * 构造 `miui.focus.param` 的 JSON 文本。
     *
     * 岛的可视区域只够“图标 + 标题 + 右侧一个数字”，[rightText] 就是那个数字（进度、耗时、
     * tok/s）；[content] 只在展开态显示。
     */
    fun buildParam(
        title: String,
        content: String,
        rightText: String? = null,
        ticker: String? = null,
        // 岛的摘要态空间很小，前缀会和标题挤在一起，默认不显示。
        frontTitle: String = "",
    ): String {
        val pic = JSONObject()
            .put("type", 1)
            .put("pic", ICON_KEY)
            .put("loop", false)
            .put("autoplay", false)
            .put("number", 0)

        val textInfo = JSONObject()
            .put("title", title)
            .put("content", content)
            .put("useHighLight", true)
            // 系统在浅色毛玻璃上仍给白字，几乎不可读；强制用岛强调色。
            .put("showHighlightColor", true)
        if (frontTitle.isNotBlank()) textInfo.put("frontTitle", frontTitle)

        val left = JSONObject()
            .put("type", 1)
            .put("picInfo", pic)
            .put("textInfo", textInfo)

        val bigArea = JSONObject().put("imageTextInfoLeft", left)
        if (!rightText.isNullOrBlank()) {
            bigArea.put(
                "imageTextInfoRight",
                JSONObject()
                    .put("type", 2)
                    .put(
                        "textInfo",
                        JSONObject()
                            .put("title", rightText)
                            .put("useHighLight", true)
                            .put("showHighlightColor", true),
                    ),
            )
        }

        val island = JSONObject()
            .put("islandProperty", 1)
            .put("islandPriority", 2)
            .put("islandTimeout", 60)
            .put("highlightColor", "#2F6BFF")
            .put("islandOrder", false)
            .put("dismissIsland", false)
            .put("maxSize", false)
            .put("needCloseAnimation", true)
            .put("bigIslandArea", bigArea)
            .put("smallIslandArea", JSONObject().put("picInfo", pic))

        val iconText = JSONObject()
            .put(
                "animIconInfo",
                JSONObject()
                    .put("type", 0)
                    .put("src", FOCUS_ICON_KEY)
                    .put("loop", true)
                    .put("autoplay", true),
            )
            .put("title", title)
            .put("content", content)

        val paramV2 = JSONObject()
            .put("protocol", 3)
            .put("business", "weixuan")
            .put("updatable", true)
            .put("enableFloat", false)
            .put("isShowNotification", false)
            .put("islandFirstFloat", false)
            .put("param_island", island)
            .put("iconTextInfo", iconText)
            .put("aodTitle", content)
            .put("aodPic", AOD_PIC_KEY)
            .put(
                "baseInfo",
                JSONObject()
                    .put("title", title)
                    .put("content", content)
                    .put("type", 2),
            )
        if (!ticker.isNullOrBlank()) paramV2.put("ticker", ticker)

        return JSONObject()
            .put("param_v2", paramV2)
            // 只上岛，不进通知栏：焦点通知的横幅会盖住胶囊，任务态用岛表达就够了。
            .put("isShowNotification", false)
            .toString()
    }

    /** 关闭岛（任务结束时调用，避免挂在状态栏上直到超时）。 */
    fun buildDismissParam(): String {
        val island = JSONObject()
            .put("islandProperty", 1)
            .put("dismissIsland", true)
            .put("needCloseAnimation", true)
        val paramV2 = JSONObject()
            .put("protocol", 3)
            .put("business", "hyper_island_dispatch")
            .put("updatable", false)
            .put("param_island", island)
        return JSONObject()
            .put("param_v2", paramV2)
            .put("isShowNotification", true)
            .toString()
    }

    fun publish(
        context: Context,
        title: String,
        content: String,
        rightText: String? = null,
        ticker: String? = null,
    ) {
        send(context, ACTION_PUBLISH, buildParam(title, content, rightText, ticker))
    }

    fun dismiss(context: Context) {
        send(context, ACTION_DISMISS, buildDismissParam())
    }

    /**
     * 直发模式（调试用）：由微玄自身包名投递，不经过 SystemUI 桥接。
     * 用来验证 HyperOS 是否对三方包名的 `miui.focus.param` 放行。
     */
    fun publishDirect(
        context: Context,
        title: String,
        content: String,
        rightText: String? = null,
    ): Boolean = runCatching {
        val manager = context.getSystemService(android.app.NotificationManager::class.java)
            ?: return@runCatching false
        if (manager.getNotificationChannel(DIRECT_CHANNEL) == null) {
            manager.createNotificationChannel(
                android.app.NotificationChannel(
                    DIRECT_CHANNEL,
                    "超级岛探测",
                    android.app.NotificationManager.IMPORTANCE_HIGH,
                ),
            )
        }
        val notification = android.app.Notification.Builder(context, DIRECT_CHANNEL)
            .setSmallIcon(cn.yangrq.weixuan.R.drawable.ic_notification)
            .setContentTitle(title)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(android.app.Notification.CATEGORY_PROGRESS)
            .addExtras(
                android.os.Bundle().apply {
                    putString(EXTRA_PARAM, buildParam(title, content, rightText))
                    // picInfo 里的 pic 只是 key，真正的图必须在这个 Bundle 里以 Icon 形式注册，
                    // 否则岛会整块降级成 fallback 图标、文字也不渲染。
                    putBundle("miui.focus.pics", islandPics(context))
                },
            )
            .build()
        manager.notify(nextDirectId(), notification)
        true
    }.getOrDefault(false)

    fun dismissDirect(context: Context) {
        runCatching {
            val manager = context.getSystemService(android.app.NotificationManager::class.java)
                ?: return
            // 同包多条 focus 通知会互相压制，调试期整段清掉。
            for (id in DIRECT_NOTIFICATION_ID until DIRECT_NOTIFICATION_ID + 200) {
                manager.cancel(id)
            }
        }
    }

    private const val DIRECT_CHANNEL = "wx_island_probe_v2"
    private const val DIRECT_NOTIFICATION_ID = 9001

    /**
     * 每次投放换一个通知 id：系统对同 id 的重复 notify 按「更新」处理，岛不会重播入场动画，
     * 会表现为「发了几次但只出现一次」。
     */
    private val directSequence = java.util.concurrent.atomic.AtomicInteger(0)

    private fun nextDirectId(): Int =
        DIRECT_NOTIFICATION_ID + directSequence.incrementAndGet() % 200

    /** 岛引用的三张图：岛内图标、焦点图标、AOD 图。缺任何一张都会让对应区域空白。 */
    private fun islandPics(context: Context): android.os.Bundle {
        val icon = android.graphics.drawable.Icon.createWithResource(
            context,
            cn.yangrq.weixuan.R.drawable.ic_island_icon,
        )
        return android.os.Bundle().apply {
            putParcelable(ICON_KEY, icon)
            putParcelable(FOCUS_ICON_KEY, icon)
            putParcelable(AOD_PIC_KEY, icon)
        }
    }

    private fun send(context: Context, action: String, param: String) {
        val intent = Intent(action)
            .putExtra(EXTRA_PARAM, param)
            // 定向给 SystemUI：桥接在那边注册的是 RECEIVER_EXPORTED，
            // 不能再用 sendBroadcast(intent, PERMISSION) 让接收方持权限——SystemUI
            // 不持有微玄的签名权限，那样发出去会被直接丢掉。
            .setPackage(SYSTEM_UI_PACKAGE)
        runCatching { context.sendBroadcast(intent) }
    }
}
