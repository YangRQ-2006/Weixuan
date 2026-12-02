package cn.yangrq.weixuan.local

import android.util.Log
import cn.yangrq.weixuan.agent.runtime.AgentExecutionService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicInteger

/**
 * 引擎空闲守卫（2026-12-02）。
 *
 * 背景：熄屏 / 退后台的卸载逻辑都有一道 `hasActiveWork` 门控——任务跑到一半时不能把
 * llama-server 抽走，否则流式输出会中断。但此前**没有任何代码在任务结束后补一次卸载**：
 * 「熄屏时正好在跑任务」或「退后台时正好在跑任务」的情况下，卸载被跳过，任务结束后引擎
 * 就永久留在后台，2.4 GB 权重常驻 + slot 轮询周期唤醒 → 待机耗电飙升。这就是用户反馈的
 * 「没开服务器模式，后台疯狂耗电」。
 *
 * 现在统一收敛到这里：任何一次「可能该卸载」的时机（任务结束、熄屏、退后台、服务销毁）
 * 都调用 [maybeUnload]，由本对象做三重判定 + 防抖：
 *  1. 服务器模式开启 → 不动（那是常驻推理服务器的设计用途）；
 *  2. 仍有活动租约（Agent/推理在跑）→ 不动；
 *  3. 界面仍可见且亮屏 → 不动（保持热态，下一次交互不用等 30 秒加载）。
 * 只有「不可见或熄屏 + 无任务」才真正卸载。
 */
object LocalEngineIdleGuard {
    private const val TAG = "LocalIdleGuard"

    /** 界面是否可见（ProcessLifecycleOwner STARTED 之后为 true）。 */
    @Volatile
    private var appVisible = false

    /** 屏幕是否点亮（ACTION_SCREEN_ON / OFF 维护）。 */
    @Volatile
    private var screenOn = true

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** 每次调用递增，用作防抖令牌：期间有新调用就让旧的一次作废。 */
    private val generation = AtomicInteger(0)

    private var pending: Job? = null

    fun setAppVisible(visible: Boolean) {
        appVisible = visible
    }

    fun setScreenOn(on: Boolean) {
        screenOn = on
    }

    /**
     * 请求一次「条件卸载」。延迟 3 秒执行，给连续的事件（熄屏紧接着退后台、任务结束紧接着
     * 下一轮）留合并窗口，避免反复卸载/加载。
     */
    fun maybeUnload(reason: String) {
        val token = generation.incrementAndGet()
        pending?.cancel()
        pending = scope.launch {
            delay(UNLOAD_DELAY_MS)
            if (token != generation.get()) return@launch
            if (!shouldUnload()) {
                Log.i(TAG, "跳过卸载（$reason）：可见=$appVisible 亮屏=$screenOn " +
                    "服务器模式=${LocalSettings.localServerEnabled} " +
                    "有任务=${AgentExecutionService.hasActiveWork}")
                return@launch
            }
            Log.i(TAG, "执行卸载（$reason）：可见=$appVisible 亮屏=$screenOn")
            runCatching { GenieXLocalEngine.unload() }
                .onFailure { Log.w(TAG, "卸载失败（$reason）：${it.message}") }
        }
    }

    private fun shouldUnload(): Boolean {
        if (LocalSettings.localServerEnabled) return false
        if (AgentExecutionService.hasActiveWork) return false
        // 前台且亮屏：保持热态
        if (appVisible && screenOn) return false
        return true
    }

    private const val UNLOAD_DELAY_MS = 3_000L
}
