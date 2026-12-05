package cn.yangrq.weixuan.hook.system

import cn.yangrq.weixuan.core.HookRegistrar
import cn.yangrq.weixuan.core.HookSupport

import android.content.Context
import java.util.Collections
import java.util.WeakHashMap

/**
 * 放开超级岛的焦点通知准入，仅对微玄自己生效。
 *
 * HyperOS 的岛不是「带了 miui.focus.param 就上岛」，还要过 SystemUI 插件里的两道校验：
 * `miui.systemui.notification.NotificationSettingsManager.canShowFocus/canCustomFocus`
 * 和 `miui.systemui.notification.focus.SignatureChecker.checkSignatures`。三方应用没有焦点
 * 通知权限，通知会退化成普通通知（或只剩一个空壳胶囊）。
 *
 * 这两个类不在 SystemUI 默认 classLoader 里，而是由焦点通知插件在运行时加载，
 * 所以要挂 `PluginInstance$PluginFactory.createPluginContext`，从返回的 Context 里取
 * 插件的 classLoader 再挂钩。
 */
internal object HyperIslandFocusUnlock {

    private const val TARGET_PACKAGE = "cn.yangrq.weixuan"
    private const val PLUGIN_FACTORY = "com.android.systemui.shared.plugins.PluginInstance\$PluginFactory"
    private const val SETTINGS_MANAGER = "miui.systemui.notification.NotificationSettingsManager"
    private const val SIGNATURE_CHECKER = "miui.systemui.notification.focus.SignatureChecker"

    private val hookedLoaders = Collections.synchronizedSet(
        Collections.newSetFromMap(WeakHashMap<ClassLoader, Boolean>()),
    )

    fun install(hooks: HookRegistrar, classLoader: ClassLoader) {
        // 这段跑在 SystemUI 主线程的插件初始化路径上，任何异常都不能抛出去。
        runCatching {
            if (!hookTargets(hooks, classLoader)) hookPluginFactory(hooks, classLoader)
        }.onFailure {
            hooks.logger.warn("超级岛准入安装失败 ${it.javaClass.simpleName}")
        }
    }

    private fun hookPluginFactory(hooks: HookRegistrar, classLoader: ClassLoader) {
        val factory = HookSupport.findClassOrNull(classLoader, PLUGIN_FACTORY)
        if (factory == null) {
            hooks.missing(
                id = "island.plugin-factory",
                description = PLUGIN_FACTORY,
                detail = "未找到插件工厂，超级岛准入无法放开",
            )
            return
        }
        val methods = factory.declaredMethods.filter { it.name == "createPluginContext" }
        if (methods.isEmpty()) {
            hooks.missing(
                id = "island.plugin-factory",
                description = PLUGIN_FACTORY,
                detail = "未找到 createPluginContext",
            )
            return
        }
        methods.forEachIndexed { index, method ->
            hooks.intercept(
                id = "island.plugin-factory.$index",
                executable = method,
                description = "PluginFactory.createPluginContext",
            ) { chain ->
                val result = chain.proceed()
                (result as? Context)?.classLoader?.let { hookTargets(hooks, it) }
                result
            }
        }
        hooks.logger.info("超级岛准入：等待焦点通知插件加载")
    }

    private fun hookTargets(hooks: HookRegistrar, classLoader: ClassLoader): Boolean {
        if (hookedLoaders.contains(classLoader)) return true
        var hooked = false

        HookSupport.findClassOrNull(classLoader, SETTINGS_MANAGER)?.let { clazz ->
            clazz.declaredMethods
                .filter {
                    (it.name == "canShowFocus" || it.name == "canCustomFocus") &&
                        it.returnType == Boolean::class.javaPrimitiveType
                }
                .forEach { method ->
                    hooks.intercept(
                        id = "island.focus.${method.name.lowercase()}",
                        executable = method,
                        description = "${clazz.simpleName}.${method.name}",
                    ) { chain -> decide(chain) }
                    hooked = true
                }
        }

        HookSupport.findClassOrNull(classLoader, SIGNATURE_CHECKER)?.let { clazz ->
            clazz.declaredMethods
                .filter {
                    it.name == "checkSignatures" &&
                        it.returnType == Boolean::class.javaPrimitiveType
                }
                .forEach { method ->
                    hooks.intercept(
                        id = "island.signature.${method.name.lowercase()}",
                        executable = method,
                        description = "${clazz.simpleName}.${method.name}",
                    ) { chain -> decide(chain) }
                    hooked = true
                }
        }

        if (hooked) hookedLoaders.add(classLoader)
        return hooked
    }

    /**
     * 参数里带了别的包名就交回原逻辑，只拦微玄自己；参数里没有包名（按 uid 查等）
     * 时无法区分调用方，按放行处理——与同类模块的做法一致。
     */
    private fun decide(chain: io.github.libxposed.api.XposedInterface.Chain): Any? {
        val args = chain.getArgs()
        val foreign = args.any { it is String && it.contains('.') && it != TARGET_PACKAGE }
        return if (foreign) chain.proceed() else true
    }
}
