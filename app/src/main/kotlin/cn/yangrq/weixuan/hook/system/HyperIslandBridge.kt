package cn.yangrq.weixuan.hook.system

import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import cn.yangrq.weixuan.agent.notification.HyperIslandProtocol
import cn.yangrq.weixuan.core.HookRegistrar
import cn.yangrq.weixuan.core.HookSupport
import cn.yangrq.weixuan.core.ModuleLogger

/**
 * 在 SystemUI 进程里代发超级岛通知。
 *
 * 为什么绕到 SystemUI：HyperOS 的岛只接受系统身份（pkg=com.android.systemui）的
 * `miui.focus.param` 通知，三方包名直发会被白名单丢弃——`io.github.hyperisland`
 * 也是靠注入 SystemUI 才生效的。这里不碰 system_server 的入参，只在 SystemUI 内部
 * 用自身 Context 发通知，包名与 uid 天然就是系统身份，风险面最小。
 */
internal object HyperIslandBridge {

    private const val CHANNEL_ID = "hyperisland_dispatcher"
    private const val NOTIFICATION_ID = 0x4D58_4B31
    private const val TAG = "weixuan.island"
    private const val WEIXUAN_PACKAGE = "cn.yangrq.weixuan"

    @Volatile
    private var installed = false

    /**
     * 挂在 `SystemUIService.onCreate` 上取 SystemUI 的 Context：`onPackageReady` 阶段
     * `ActivityThread.currentApplication()` 还是 null，直接取会拿不到。
     */
    fun install(hooks: HookRegistrar, classLoader: ClassLoader) {
        if (installed) return
        val serviceClass = HookSupport.findClassOrNull(
            classLoader,
            "com.android.systemui.SystemUIService",
        )
        val onCreate = serviceClass?.declaredMethods?.firstOrNull {
            it.name == "onCreate" && it.parameterCount == 0
        }
        if (onCreate == null) {
            hooks.missing(
                id = "island.bridge.service",
                description = "SystemUIService.onCreate",
                detail = "未找到 SystemUIService.onCreate，超级岛桥接未注册",
            )
            return
        }
        hooks.intercept(
            id = "island.bridge.service",
            executable = onCreate,
            description = "SystemUIService.onCreate",
        ) { chain ->
            val result = chain.proceed()
            val context = (chain.getThisObject() as? ContextWrapper)?.baseContext
            if (context != null) register(context, hooks.logger)
            result
        }
    }

    private fun register(context: Context, logger: ModuleLogger) {
        if (installed) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(receiverContext: Context, intent: Intent) {
                // 通道要跨进程送达，只能导出注册，因此发送方身份要自己校验。
                if (!fromWeixuan()) {
                    logger.warn("HyperIsland: 忽略非微玄来源的投放")
                    return
                }
                runCatching { handle(receiverContext, intent) }
                    .onFailure { logger.warn("HyperIsland: 处理投放失败 ${it.javaClass.simpleName}") }
            }

            private fun fromWeixuan(): Boolean {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return true
                val pkg = runCatching { sentFromPackage }.getOrNull() ?: return true
                return pkg == WEIXUAN_PACKAGE
            }
        }
        val filter = IntentFilter().apply {
            addAction(HyperIslandProtocol.ACTION_PUBLISH)
            addAction(HyperIslandProtocol.ACTION_DISMISS)
        }
        installed = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.registerReceiver(receiver, filter, null, null, Context.RECEIVER_EXPORTED)
            } else {
                context.registerReceiver(receiver, filter)
            }
        }.onFailure {
            logger.warn("HyperIsland: 注册桥接广播失败 ${it.javaClass.simpleName}")
        }.isSuccess
        if (installed) logger.info("HyperIsland: 桥接已就绪（SystemUI 身份投递）")
    }

    private fun handle(context: Context, intent: Intent) {
        val param = intent.getStringExtra(HyperIslandProtocol.EXTRA_PARAM) ?: return
        when (intent.action) {
            HyperIslandProtocol.ACTION_PUBLISH -> publish(context, param)
            HyperIslandProtocol.ACTION_DISMISS -> dismiss(context)
            else -> Unit
        }
    }

    private fun publish(context: Context, param: String) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        ensureChannel(manager)
        val notification = Notification.Builder(context, CHANNEL_ID)
            // 系统资源图标：在 SystemUI 进程里引用不到微玄的 drawable。
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("微玄")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_PROGRESS)
            // SECRET：通知本身对用户不可见，只作为岛的参数载体，避免横幅盖住胶囊。
            .setVisibility(Notification.VISIBILITY_SECRET)
            .addExtras(
                Bundle().apply {
                    putString(HyperIslandProtocol.EXTRA_PARAM, param)
                    putString("hyperisland_source_pkg", context.packageName)
                    // 岛引用的图标必须显式注册，且这里跑在 SystemUI 进程，
                    // 资源 id 属于微玄包，必须用包名限定解析。
                    putBundle("miui.focus.pics", islandPics())
                },
            )
            .build()
        manager.notify(TAG, NOTIFICATION_ID, notification)
    }

    private fun dismiss(context: Context) {
        context.getSystemService(NotificationManager::class.java)
            ?.cancel(TAG, NOTIFICATION_ID)
    }

    private fun islandPics(): Bundle {
        // 用品牌方形图（玉璧爻象），不要再用 ic_notification 那套旧的四圆点单色图。
        val icon = Icon.createWithResource(
            "cn.yangrq.weixuan",
            cn.yangrq.weixuan.R.drawable.ic_island_icon,
        )
        return Bundle().apply {
            putParcelable("miui.focus.pic_key_island_icon", icon)
            putParcelable("miui.focus.pic_key_focus_icon", icon)
            putParcelable("miui.focus.pic_aod", icon)
        }
    }

    private fun ensureChannel(manager: NotificationManager) {
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "HyperIsland", NotificationManager.IMPORTANCE_HIGH)
                .apply { setShowBadge(false) },
        )
    }
}
