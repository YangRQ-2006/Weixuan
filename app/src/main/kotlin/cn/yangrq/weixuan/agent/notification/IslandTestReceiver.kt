package cn.yangrq.weixuan.agent.notification

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * 调试入口：通过 adb 触发一次超级岛投放，用来验证 SystemUI 侧桥接是否生效。
 * 不参与任何业务流程，可随时删除。
 */
internal class IslandTestReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        // 只认调试用的固定 action，避免外部应用随便发个广播就让微玄弹岛。
        when (intent.action) {
            HyperIslandProtocol.ACTION_DISMISS -> {
                HyperIslandProtocol.dismiss(context)
                HyperIslandProtocol.dismissDirect(context)
            }
            ACTION_TEST -> HyperIslandProtocol.publish(
                context,
                title = "微玄桥接自检",
                content = "SystemUI 身份代发 · 展开可见详情",
                rightText = "63%",
            )
            else -> Unit
        }
    }

    companion object {
        const val ACTION_TEST = "cn.yangrq.weixuan.action.ISLAND_TEST"
    }
}
