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
        // 回到前台就撤销待执行的卸载：否则「切出去 3 秒再切回来」会白丢一次热态。
        if (visible) cancelPending()
    }

    fun setScreenOn(on: Boolean) {
        screenOn = on
        if (on) cancelPending()
    }

    private fun cancelPending() {
        generation.incrementAndGet()
        pending?.cancel()
        pending = null
    }

    /**
     * 请求一次「条件卸载」。
     *
     * 宽限期分档（2026-12-03）：
     *  - 熄屏 → [SCREEN_OFF_DELAY_MS]：真正的后台耗电大头，快速回收；
     *  - 退后台 / 任务结束 / 服务销毁 → [BACKGROUND_GRACE_MS]：主用法是「发任务 → 切到别的 App →
     *    回来」，3 秒就卸会把热态白白丢掉，下次请求要重新读 2.6GB 权重（实测 13–15 秒）。
     *    宽限期内回前台会通过 [setAppVisible] 撤销卸载。
     */
    fun maybeUnload(reason: String) {
        val delayMs = if (reason == REASON_SCREEN_OFF) SCREEN_OFF_DELAY_MS else BACKGROUND_GRACE_MS
        val token = generation.incrementAndGet()
        pending?.cancel()
        pending = scope.launch {
            delay(delayMs)
            if (token != generation.get()) return@launch
            if (!shouldUnload()) {
                Log.i(TAG, "跳过卸载（$reason）：可见=$appVisible 亮屏=$screenOn " +
                    "服务器模式=${LocalSettings.localServerEnabled} " +
                    "有任务=${AgentExecutionService.hasActiveWork}")
                return@launch
            }
            Log.i(TAG, "执行卸载（$reason）：可见=$appVisible 亮屏=$screenOn 等待=${delayMs}ms")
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

    /** 熄屏原因码：与 EtaApp 的调用点保持一致。 */
    const val REASON_SCREEN_OFF = "screen_off"

    private const val SCREEN_OFF_DELAY_MS = 3_000L

    /**
     * 退后台的宽限期（90 秒）。
     *
     * 取值依据：冷加载实测 13–15 秒，而用户「切出去看一眼再回来」通常在 1 分钟内；
     * 90 秒内回来仍是热态，超过则回收，兼顾待机功耗。
     */
    private const val BACKGROUND_GRACE_MS = 90_000L
}
