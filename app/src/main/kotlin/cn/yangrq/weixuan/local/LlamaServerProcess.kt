package cn.yangrq.weixuan.local

import android.content.Context
import android.util.Log
import cn.yangrq.weixuan.config.LocalServerPrefs
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 自建 llama.cpp runtime（llama-server 子进程）管理器。
 *
 * 为什么自建：GenieX SDK 的模型加载是大块预分配（实测 14B 加载 RSS 冲到 4.3GB+ 并拖垮
 * 整个系统，Launcher 被杀、桌面壁纸丢失）；而官方 llama.cpp 的 mmap 是按需分页
 * （9GB 模型仅需几百 MB 物理内存）+ 支持 KV 量化（内存减半）、flash-attn、prompt cache。
 *
 * 二进制以 libllama-server.so 形式打包在 nativeLibraryDir（Android 可执行文件规范），
 * 监听与微玄原服务相同的端口，Agent 侧零改动。
 */
object LlamaServerProcess {
    private const val TAG = "LlamaServer"

    /** 含原生 MTP 头（blk.32.nextn 块）的 GGUF 架构 —— draft-mtp 投机解码仅对其启用。 */
    private const val MTP_ARCH = "qwen35"

    @Volatile
    private var process: Process? = null

    /** 当前子进程的监听端口与 slot 缓存文件名（用于跨重启复用系统提示 KV）。 */
    @Volatile
    private var activePort: Int = -1
    @Volatile
    private var activeSlotName: String? = null

    /**
     * **实际生效**的上下文窗口（token）。
     *
     * 为什么需要它：窗口由内存阶梯 `8192/6144/4096` 按可用内存现算（见 [LocalMemoryModel.plan]），
     * 未必等于 [LocalMemoryModel.DEFAULT_CTX_CAP]。而工具/历史的 token 预算必须按**真实窗口**分配
     * —— 否则阶梯落到 4096 时预算仍按 6144 算，请求就会撑爆上下文（2026-10-04 实测
     * `in=6122 / ctx=6144` → `run_failed` 就是这个类型的问题）。
     *
     * 0 表示尚未加载，读取方应回退到 [LocalMemoryModel.DEFAULT_CTX_CAP]。
     */
    @Volatile
    var activeContextSize: Int = 0
        private set

    /**
     * slot 快照的**定时保存**任务（方案 A，2026-10-04）。
     *
     * 为什么不能只在 `stop()` 里存：微玄的引擎跑在前台 Service 里保活，
     * 用户日常是「打开→用→切走/划掉」，`stop()` 根本不会被调用
     * —— 实测首跑 `slot restore` 永远返回 400（文件不存在），功能收益为零。
     *
     * 所以改成：READY 之后起一个后台任务，**轮询着存**——
     * save 的响应自带 `n_saved`（槽里有几个 token）与 `n_written`（写了多少字节），
     * 用它判断「槽里有没有货」即可，不需要额外的 `--slots` 端点。
     * 存到有货就收工（含 System Prompt 的前缀 KV 已经落盘），整个进程生命周期只存一次。
     */
    private val slotScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var slotSaveJob: Job? = null

    /** 快照文件上限：超出就删掉（KV 实测 ≈147KB/token，8k 提示可达 ~1.2GB，得有个闸门）。 */
    private const val SLOT_MAX_BYTES = 1200L * 1024 * 1024

    /**
     * f16 KV 的实测体积：约 147 KB/token（见 [pruneStaleSlots] 注释）。
     * 用来在**写盘之前**估算快照大小，避免「先写 1.2GB 再删」这种纯浪费。
     */
    private const val SLOT_BYTES_PER_TOKEN = 147L * 1024

    /**
     * 加载状态机（2026-09-30 新增）。
     *
     * 存在的原因：Agent 侧过去用 [isRunning]（= 本进程是否持有子进程句柄）判断"要不要等
     * 本地模型冷启动"。一旦自动加载失败（旧门控要求 6099MB，启动时几乎不可能满足），它
     * 立刻为 false，Agent 就直接发请求 → 连接被拒 → 用户看到「模型请求重试」。
     * 改为上报显式状态后，Agent 可以"加载中就等它、失败时直接给出原因"，不再靠连接错误猜。
     */
    enum class LoadState { IDLE, LOADING, READY, FAILED }

    /**
     * 是否强制 `-nkvo`（--no-kv-offload，把 K/Q/V 与 KV cache 留在 CPU）。
     *
     * **默认 false** —— 2026-10-04 实测撤销：去掉它 decode **+55%**（7.05 → 10.94 t/s，
     * 同 prompt 3162 token），且带真实图片的多模态请求验证通过。详见 [buildCommand] 里
     * mmprojArgs 处的完整取证。
     *
     * 仅当某次构建变化让 ROPE abort 复发（症状＝模型加载失败）时，把它改回 true 兜底。
     */
    private const val FORCE_NO_KV_OFFLOAD = false

    @Volatile
    var loadState: LoadState = LoadState.IDLE
        private set

    /** 最近一次加载失败的可读原因（供 UI / Agent 直接展示，取代泛化的重试链）。 */
    @Volatile
    var lastFailureReason: String? = null
        private set

    /** 实际生效的后端：降级发生后可能与设置不同，UI 可据此提示"已降级"。 */
    @Volatile
    var activeBackend: LocalBackend? = null
        private set

    /**
     * 这次失败是否值得换一个后端再试。
     *
     * 只有「后端/设备初始化类」失败置 true：进程提前退出、就绪超时、启动抛异常、
     * 后端×量化不兼容。内存不足、二进制缺失、端口被占之类换后端也救不回来，保持 false。
     */
    @Volatile
    private var lastFailureRetryable = false

    private fun fail(reason: String, retryOtherBackend: Boolean = false): Boolean {
        loadState = LoadState.FAILED
        lastFailureReason = reason
        lastFailureRetryable = retryOtherBackend
        Log.e(TAG, "加载失败：$reason")
        return false
    }

    fun isRunning(): Boolean = process?.isAlive == true

    /** 当前服务的模型路径（供图像生成引擎做 LLM 恢复用；未启动返回 null） */
    fun currentModelPath(): String? = lastModelPath

    /** 当前服务端口（未启动返回 -1） */
    fun currentPort(): Int = activePort

    /**
     * 启动 llama-server。参数（全部来自官方 llama.cpp，2026-09-25 源码确认）：
     * - `-ctk/-ctv`：KV cache 类型。**默认 f16**（保守选择），仅当 f16 装不下时降 q8_0。
     *
     *   ⚠️ 关于「q8_0 KV 到底慢不慢」，历史上得到过**三个互相矛盾**的结论，根因是测量协议有缺陷：
     *   早两次测的是「1~2 个 token 的样本」（提示词让模型回 "OK" 就 EOS 了），等于在测首 token 延迟；
     *   而且**混淆变量是设备状态而不是 KV 类型** —— 2026-10-02 用「强制长输出 + cache_prompt:false
     *   + 同轮内配对」的正确协议测出：同一轮里 f16 与 q8_0 只差 <2%（16.45 vs 16.22；7.14 vs 7.25），
     *   而**跨轮次**的绝对速度在 ~16 t/s 与 ~7.2 t/s 之间摆动，差 2.3 倍。
     *   也就是说：**KV 类型对 decode 速度的影响在当前证据下测不出**，之前那个「1.7×/2.5×」的差值
     *   是设备状态被错误归因给了 KV 类型。
     *   唯一确定性结论：`-ctk/-ctv q4_0` 会 3/3 直接把进程打死，HTP 不支持，绝对不要用。
     *
     *   结论：保持 f16 默认（无速度代价的保守选择）；内存吃紧时降 q8_0 也**未必有速度损失**，
     *   可以放心用作兜底。若要做定论，需要先把「设备状态」这个变量控制住（比如固定大核策略、
     *   冷却后再测、同轮配对 + ≥5 轮取中位数）。
     *
     * - `-fa on`：flash attention（更快 prefill）
     * - `--mmap`（默认）：权重按需分页（14B 只驻留几百 MB —— 解决崩溃的核心）。
     *   注意 `--no-mmap`（PocketOrca 的 htp 口味参数）在 2.5GB 模型上**实测必崩**，不要照抄。
     * - `-c`：上下文窗口，由 [LocalMemoryModel] 按 GGUF 架构账本与可用内存决策
     * - `-ub`：**不显式指定**，用 llama.cpp 默认 512。2026-10-02 用 cache_prompt=false
     *   的干净方法学做过 ub 512/1024/2048 × 3 轮交替 A/B：decode 中位数 15.32 / 15.79 / 14.91，
     *   差异完全落在跑内方差内 —— PocketOrca 的 `-ub 1024` 在本机**没有收益**，不要抄。
     *
     * @param contextSize 上下文窗口上限（不是固定值；实际窗口取"装得下的最大档"）。
     *   默认为 [LocalMemoryModel.DEFAULT_CTX_CAP]，需要长会话时可调大。
     */
    /**
     * 加载前的分层温和内存整理（2026-09-27）。
     *
     * L1 —— 附属进程（零影响）：小程序运行时（:appbrand/:miniapp）、WebView/浏览器内核
     *       （:xweb/:sandbox）、可重建的后台服务进程（:service/:push/:remote/:daemon）。
     *       这些进程承载的都是"随时可重建"的缓存式负载。
     * L2 —— 无关 App 的后台进程（`am kill <pkg>`，Android 官方语义：只结束后台、绝不碰
     *       前台/可见进程；被结束的 App 下次使用时正常冷启动）。
     * L3 —— 清 page cache（兜底，无副作用）。
     *
     * **白名单保护**（绝不触碰）：微玄自身、系统关键进程（system_server/systemui/桌面/
     * 输入法/电话/蓝牙/安全中心）。实测：微信 :appbrand0/1 + :xweb 组合释放 ~768MB。
     */
    private fun releaseExpendableProcesses(): Int {
        val before = readAvailMb()
        val protected = buildString {
            append("android|com.android.systemui|com.miui.home|com.android.settings|")
            append("cn.yangrq.weixuan|com.android.phone|com.android.server.telecom|")
            append("com.android.bluetooth|com.miui.securitycenter|com.miui.powerkeeper|")
            append("com.android.inputmethod|com.baidu.input|com.sohu.inputmethod|")
            append("com.miui.wallpaper|com.android.providers|com.miui.contentcatcher|")
            // 太墟（TaiXu Harness）：本机的 AI 宿主 App。它跑在前台时会因为下面 L2 的
            // `am kill <第三方包>` 被一起杀掉——实测 2026-09-30：只要用户在微玄里加载
            // 本地模型，太墟进程就被回收，AI 会话随之中断（工具报"应用进程中断"、PRoot
            // 运行时失效）。它不是"可回收的缓存式负载"，必须保护。
            append("top.wkbin.taixu")
        }
        runCatching {
            // L1：精确结束附属进程（不碰任何主体进程）
            val l1 = "for p in /proc/[0-9]*; do " +
                "n=\$(tr '\\0' '\\n' < \$p/cmdline 2>/dev/null | head -1); " +
                "case \"\$n\" in " +
                "*:appbrand*|*:miniapp*|*:xweb*|*:sandbox*|*:service*|*:push*|*:remote*|*:daemon*" +
                ") kill \${p#/proc/} 2>/dev/null;; esac; " +
                "done"
            ProcessBuilder("/system/bin/su", "-c", l1)
                .redirectErrorStream(true).start().waitFor()

            // L2：结束无关 App 的后台（am kill 只杀后台；白名单跳过）
            val l2 = "for pkg in \$(pm list packages -3 2>/dev/null | sed 's/package://'); do " +
                "case \"\$pkg\" in $protected) continue;; esac; " +
                "am kill \"\$pkg\" >/dev/null 2>&1; " +
                "done"
            ProcessBuilder("/system/bin/su", "-c", l2)
                .redirectErrorStream(true).start().waitFor()

            // L3：丢弃页缓存兜底
            ProcessBuilder("/system/bin/su", "-c", "sync; echo 1 > /proc/sys/vm/drop_caches")
                .redirectErrorStream(true).start().waitFor()
        }
        Thread.sleep(1000)
        val after = readAvailMb()
        Log.i(TAG, "分层内存整理：${before}MB → ${after}MB（+${after - before}MB）")
        return after - before
    }

    private fun readAvailMb(): Int = runCatching {
        File("/proc/meminfo").readLines()
            .firstOrNull { it.startsWith("MemAvailable") }
            ?.filter { it.isDigit() }?.toInt()?.div(1024)
            ?: 0
    }.getOrDefault(0)

    /**
     * CPU 线程数（2026-09-30：由硬编码 4 改为按核心数自适应）。
     *
     * 本机 8 核 → 取 4，与旧值一致，所以这次改动**不会**直接改变本机行为；
     * 真正要调大必须靠在**冷却状态下**做 A/B 才能确认（当前设备 60~65°C、电池 48°C、
     * 充电中，任何测速都不可信）。
     */
    private fun threadCount(): Int {
        val configured = LocalSettings.localThreads
        if (configured in 1..8) return configured
        return (Runtime.getRuntime().availableProcessors() / 2).coerceIn(4, 8)
    }

    /**
     * 串行化「拉起进程」这件事。
     *
     * 2026-12-03：实测 App 冷启动会出现**两个调用方相隔 200~300 ms 同时 start**（前台预热
     * `EtaApp.onStart` 与启动时的自动加载路径各来一次），两者都在 `isRunning()` 为 false 时
     * 通过检查 → 两个 llama-server 抢同一个端口，后一个 `couldn't bind HTTP server socket`
     * 退出，前一个独扛 2.6 GB 权重加载还被另一个进程的 repack 抢内存/CPU，最终双双超时。
     * 这里加进程级互斥：后到的调用方阻塞等待，前一个就绪后直接命中 `isRunning()` 分支返回。
     */
    private val startLock = Any()

    fun start(
        context: Context,
        modelPath: String,
        port: Int,
        contextSize: Int = LocalMemoryModel.DEFAULT_CTX_CAP,
    ): Boolean = synchronized(startLock) {
        val preferred = LocalBackend.fromId(LocalSettings.localBackend)
        val chain = LocalBackend.startupChain(context, preferred)
        if (chain.size > 1) {
            Log.i(TAG, "启动降级链：${chain.joinToString(" → ") { it.id }}")
        }
        for ((index, backend) in chain.withIndex()) {
            val ok = startExclusive(context, modelPath, port, contextSize, backend)
            if (ok) {
                activeBackend = backend
                return@synchronized true
            }
            if (!lastFailureRetryable) {
                // 内存不足 / 二进制缺失 / 参数非法：换后端也一样，别白耗时间。
                activeBackend = null
                return@synchronized false
            }
            LocalBackend.noteStartupFailure(context, backend, lastFailureReason)
            val next = chain.getOrNull(index + 1)
            if (next == null) {
                activeBackend = null
                return@synchronized false
            }
            Log.w(TAG, "后端 ${backend.id} 启动失败，自动降级到 ${next.id}：$lastFailureReason")
            // 回落 IDLE，避免 UI 把中间失败态当成最终结果；最终结果由下一次 fail/success 决定。
            loadState = LoadState.IDLE
            lastFailureReason = null
        }
        activeBackend = null
        false
    }

    private fun startExclusive(
        context: Context,
        modelPath: String,
        port: Int,
        contextSize: Int,
        backendOverride: LocalBackend? = null,
    ): Boolean {
        if (isRunning()) {
            loadState = LoadState.READY
            // 引擎已在运行也可能是从旧状态恢复（如进程内早于本次调用就已启动）：
            // 这里补一次看门狗启动（幂等，门控不满足时直接返回），确保服务器模式下始终有热保护。
            ensureThermalWatchdog(context, modelPath, port)
            // 补一次保活武装（幂等；门控不满足时 LocalServerKeepAlive 会直接返回）。
            LocalServerKeepAlive.onEngineReady(context.applicationContext, modelPath, port)
            return true
        }
        // ── 后端口味解析（2026-10-02）──────────────────────────────────────────
        // 必须在最前面定下"这台机器这次到底用哪个计算单元"，后面的 argv / env 全部由它派生。
        val backend = backendOverride ?: LocalBackend.fromId(LocalSettings.localBackend)
        val nativeDir = context.applicationInfo.nativeLibraryDir
        Log.i(TAG, "后端口味：${backend.id}（${backend.label}）→ --device ${backend.device}")
        loadState = LoadState.LOADING
        lastFailureReason = null
        // ── 顺序修正（2026-09-28；2026-09-30 简化）──────────────────────────────
        // 原则不变：必须在「整理后的真实可用内存」上做决策，避免误选 q8_0——
        // HTP 上 q8_0 KV 的逐行反量化正是长上下文 decode 的主要瓶颈
        // （实测 3.1k 上下文：q8_0 4.4 tok/s vs f16 11.2 tok/s）。
        // 决策已改为按 GGUF 架构账本计算，这里只做 System.gc + 读取真实可用内存；
        //「温和整理」由下方 planner 在装不下时按需触发，不再无条件先杀一遍后台。
        System.gc()
        val availMb = readAvailMb()

        val bin = File(context.applicationInfo.nativeLibraryDir, "libllama-server.so")
        if (!bin.exists()) {
            return fail("llama-server 二进制不存在：${bin.absolutePath}")
        }
        // ── 兼容性前置门控（2026-10-02）────────────────────────────────────────
        // 抄自 PocketOrca 的兼容性体系：在**启进程之前**就判定「后端 × 量化格式 × 设备」，
        // 而不是等 llama-server 起来、甚至等 decode 慢十倍才发现不对。
        // UNSUPPORTED 直接拒绝并给出可读原因；DEGRADED 放行但记日志（UI 上也有提示）。
        val quant = ModelCompat.quantOf(File(modelPath))
        val verdict = ModelCompat.check(backend, quant)
        Log.i(TAG, "[compat] ${ModelCompat.badgeFull(verdict)}｜${quant?.describe() ?: "量化未知"}")
        if (!verdict.canRun) {
            // 换后端可能就能跑（例如某量化在 HTP 上不支持、CPU 支持），值得降级再试。
            return fail(
                "后端「${backend.label}」与本机不兼容：${verdict.headline}。${verdict.detail}",
                retryOtherBackend = true,
            )
        }
        if (verdict.level == ModelCompat.Level.DEGRADED) {
            Log.w(TAG, "[compat] DEGRADED ${verdict.headline}｜${verdict.detail}")
        }
        // 内存估算：按文件全量（mmap 不减少推理总需求）。
        val modelFile = File(modelPath)
        val fileMb = (modelFile.length() / 1024 / 1024).toInt()
        val residentMb = fileMb

        // ── 内存账本（2026-09-30 重构）──────────────────────────────────────────
        // 旧版 kvMb = ctx × 0.6(f16)/0.3(q8_0) 是拍出来的常量，比真实 KV 高 4~19 倍，
        // 连锁造成两个后果：
        // ① 可用内存 <5GB 时永远选 q8_0 —— 而 HTP 上 q8_0 KV 的逐行反量化让 decode
        //    慢 2.5 倍（3.1k 上下文实测 4.4 vs 11.2 tok/s），4B 白付了这份速度；
        // ② 需求虚高后，任何 >2.4GB 的模型都被拒（catalog 里的 8B/9B 永远进不来），
        //    且旧门控要 6099MB 才肯加载 4B，直接导致启动时自动加载必然失败。
        // 现改为读 GGUF 元数据按架构算 KV：只统计真正带 KV 的层，递归层（线性注意力）
        // 另算固定 F32 状态（与 ctx 无关）。
        // 例：Qwen3-4B = 36 层 × 2 × 8 KV头 × 128 = 0.1406 MiB/token；
        //     MiMo-V2.6-9B = 8 层 × 2 × 4 KV头 × 256 = 0.0313 MiB/token（比 4B 还省 4.5 倍）。
        val footprint = LocalMemoryModel.probe(modelFile) ?: LocalMemoryModel.fallback()
        val kind = "dense(全量 ${fileMb}MB)"
        Log.i(TAG, "内存账本：$kind | ${LocalMemoryModel.describe(footprint)}")

        // 决策：优先 f16、尽量给大窗口；装不下则先温和整理再重试，仍装不下才拒绝
        val plan = LocalMemoryModel.plan(residentMb, footprint, availMb, contextSize) ?: run {
            val freed = releaseExpendableProcesses()
            val availAfter = readAvailMb()
            Log.i(TAG, "温和整理释放 ${freed}MB（${availMb}→${availAfter}MB），重新决策")
            LocalMemoryModel.plan(residentMb, footprint, availAfter, contextSize) ?: run {
                val need = LocalMemoryModel.minNeedMb(residentMb, footprint)
                return fail(
                    "内存不足：至少需要 ${need}MB（$kind，n_ctx=${LocalMemoryModel.MIN_CTX}），" +
                        "当前 ${availAfter}MB（已温和整理 +${freed}MB）",
                )
            }
        }
        val ctx = plan.ctx
        val kvType = plan.kvType
        activeContextSize = ctx
        Log.i(TAG, "内存预检通过：${plan.summary} [$kind]")
        // MTP 投机解码（2026-10-11 启用 draft-mtp）────────────────────────
        // 旧方案（同词表小模型 draft，2026-09-27）在 NPU 上无收益（decode 持平、
        // prefill 腰斩、draft 抢占 NPU 算力）而禁用。现改用 **MTP 投机解码**：
        // Qwen3.5 GGUF 自带 blk.32.nextn.* MTP 头，草稿上下文直接建在目标模型上
        // （native 字符串 "creating MTP draft context against the target model"），
        // 不另载 draft 模型、不占额外权重内存；vocab/BOS/EOS 与目标天然一致
        // （native 校验 "draft model vocab type must match target model" 自引用恒过）。
        // 仅对含原生 MTP 头的架构启用（当前 = qwen35）；其余模型保持禁用，
        // 命令行与改动前逐字节一致。native 初始化失败会回退纯解码（不影响加载）。
        val specNgramDraftMax = LocalSettings.specNgramDraftMax
        val speculativeArgs = if (footprint.arch == MTP_ARCH) {
            Log.i(TAG, "MTP 投机解码：arch=${footprint.arch}，draft=目标模型自身（nextn 头），n_max=1")
            if (specNgramDraftMax > 0) {
                Log.i(TAG, "MTP 与 n-gram 投机二选一：当前模型自带 MTP 头，忽略 n-gram 设置")
            }
            listOf(
                "--spec-type", "draft-mtp",
                "--spec-draft-model", modelPath,
                "--spec-draft-n-max", "1",
                "--spec-draft-n-min", "1",
                "--spec-draft-p-min", "0.5",
            )
        } else if (specNgramDraftMax > 0) {
            // n-gram 投机（2026-12-02 新增，默认关闭）：不加载草稿模型、零额外权重内存，
            // 用上下文里已出现过的 token 片段做候选，交给目标模型批量验证。
            // 对工具 JSON / 代码这类重复度高的输出收益最大（实测区间 1.2–1.7×），
            // 开放式写作基本无效；因此只做成开关，是否默认启用由真机 A/B 决定。
            Log.i(TAG, "n-gram 投机解码：arch=${footprint.arch}，n-max=$specNgramDraftMax")
            listOf(
                "--spec-type", "ngram-simple",
                // 2026-12-02 真机实测修正：`--draft-max` 已废弃（服务端报 "the argument has been
                // removed"）；`--spec-ngram-mod-n-max` 只对 ngram-mod 生效。设备上 -h 的输出是
                // `--spec-draft-n-max N  number of tokens to draft (default: 3)`，ngram-simple 用它。
                "--spec-draft-n-max", specNgramDraftMax.toString(),
            )
        } else {
            emptyList()
        }

        val threads = threadCount()
        // Qwen3-VL 这类视觉模型的视觉塔走独立的 mtmd 图（不是主 GGUF 的一部分）。
        // 不传 --mmproj，模型会退化成纯文本；找不到就静默不传（纯文本模型照常）。
        val mmprojFile = modelFile.parentFile?.listFiles()
            ?.firstOrNull { f ->
            if (!f.name.startsWith("mmproj-") || !f.name.endsWith(".gguf", true) || f.length() <= 0) {
                return@firstOrNull false
            }
            // ★ 必须与【主模型】配对（2026-10-01 修正）：同一目录里可能并存多个模型的视觉塔，
            // 只按目录匹配会把别的模型的 mtmd 图挂上来 → 架构不匹配 → 加载直接失败
            // （实测表现：「运行失败」+ 4B 不再自动加载）。
            // 配对规则：双方都去掉「-<量化>.gguf」后缀后必须相等或互为前缀。
            fun stem(n: String) = n.replace(Regex("-(Q\\d[^.]*|F16|F32|BF16|IQ\\d[^.]*)\\.gguf$"), "")
                .removeSuffix(".gguf")
            val tower = stem(f.name.removePrefix("mmproj-"))
            val main = stem(modelFile.name)
            tower == main || main.startsWith(tower) || tower.startsWith(main)
        }
        val mmprojArgs = mmprojFile?.let {
            Log.i(TAG, "已附加视觉塔：${it.name}")
            // ★★ 关于 -nkvo：**2026-10-04 已实测撤销**（这是本轮最大的速度修复，+55%）★★
            //
            // 【当初为什么加】2026-10-01 判定：多模态模型的 mRoPE 会让 ggml 图出现独立的 ROPE
            // 算子，HTP 白名单没有它，而 llama.cpp 是「先把 KV 张量（cache_k_l0）预分配进 HTP0、
            // 之后才校验算子支持」→ 直接 ggml_abort / SIGABRT。当时的对策是 `-nkvo`
            // （= --no-kv-offload，cparams.offload_kqv=false）把 K/Q/V 与 KV cache 全留在 CPU。
            //
            // 【为什么现在撤销】2026-10-04 用 `scripts/bench/nkvo_test.sh` 实测（同一 prompt
            // 3162 token、ctx6144、f16、t4）：
            //   P1 mmproj + -nkvo      → decode **7.05** t/s，prefill 697
            //   P2 mmproj + 无 -nkvo   → decode **10.94** t/s（10.63/11.02/11.17），prefill 806
            //   P3 无 mmproj + 无 -nkvo → decode 10.78 t/s  ← 与 P2 持平
            //   ⇒ ① **去 -nkvo 快 +55%**；② **视觉塔本身不吃速度**（P2≈P3）。
            // 并且**带真实图片**的请求也验证通过（`imgtest.sh`）：
            //   请求 → `{"content":"蓝色背景上有一个白色的矩形。"}` 识别正确，无 abort。
            // 服务端日志显示真正跑不了的是 **CLIP 图里的少数算子**：
            //   `WARNING: the CLIP graph uses unsupported operators by the backend (HTP0)`
            //   —— 这些算子会**自动回退 CPU**，功能正常。
            // 也就是说：当初的 -nkvo 是**拿大炮打蚊子** —— 为规避视觉塔里几个算子，
            // 把**整个 KV/注意力**也推给了 CPU，而 KV 越长 CPU 越堵
            // （实测 decode 随 prompt 线性下降：每 1000 token −1.4 t/s，斜率主因就是这个）。
            //
            // 【风险与回退】若某次构建变化让 ROPE abort 复发，症状是**模型加载失败**
            // （会以「本地模型未就绪」明确报出，不再是无尽的「模型请求重试」）。
            // 回退方式：把下面 FORCE_NO_KV_OFFLOAD 改回 true 即可（单点开关）。
            if (FORCE_NO_KV_OFFLOAD) {
                Log.w(TAG, "已手动开启 NO_KV_OFFLOAD（-nkvo）：注意力将落回 CPU，decode 约降 45%")
                listOf("--mmproj", it.absolutePath, "-nkvo")
            } else {
                listOf("--mmproj", it.absolutePath)
            }
        } ?: emptyList()
        // 设备锁定参数（2026-10-02）：优先用设备探测回来的**真实**设备名，探测不到匹配设备时
        // 省略该参数（宁可退回默认枚举，也不要传非法设备名把进程直接打挂）。
        val deviceName = LocalBackend.resolveDevice(context, backend)
        val deviceArgs = deviceName?.let { listOf("--device", it) }.orEmpty()

        // ── 系统提示 KV 的跨重启复用（2026-10-02）──────────────────────────────
        // 背景：Agent 每轮带 ~8k token 的「系统提示 + 工具定义」，实测 prefill ≈1000 tok/s
        // → 冷启动光是重新 prefill 就要 ~8 秒。llama-server **在进程存活期间**本来就会
        // 复用同一 slot 的公共前缀 KV，所以真正缺的只有「跨进程重启」这一段：
        // 每次 App 重载模型/被 MIUI 杀掉后重启，都要白付一次 8 秒。
        //
        // 做法（**注意不要用 --prompt-cache**）：`--prompt-cache` 在 arg.cpp:1869 被
        // `.set_examples({LLAMA_EXAMPLE_COMPLETION})` 限死为 llama-cli 专用，server 侧
        // 根本没有消费它的代码（grep prompt_cache_file 零命中），传给 llama-server 会因
        // 「未知参数」直接退出。server 上正确的机制是 `--slot-save-path`（arg.cpp:3614
        // 明确 `.set_examples({LLAMA_EXAMPLE_SERVER})`）+ 路由
        // `POST /slots/:id_slot?action=save|restore|erase`（server-context.cpp:4791-4794）。
        //
        // 文件名绑定模型指纹：换模型后自动用另一个文件名，杜绝把 A 模型的 KV 恢复到 B 模型上。
        val slotDir = File(context.filesDir, "slotcache").apply { runCatching { mkdirs() } }
        val slotName = if (slotDir.isDirectory) {
            val fingerprint = "$modelPath|${runCatching { modelFile.length() }.getOrDefault(0L)}|" +
                runCatching { modelFile.lastModified() }.getOrDefault(0L)
            "slot_" + Integer.toHexString(fingerprint.hashCode()) + ".bin"
        } else {
            null
        }
        val slotArgs = if (slotName != null) listOf("--slot-save-path", slotDir.absolutePath) else emptyList()
        if (slotName == null) Log.w(TAG, "slot 缓存目录不可用，跳过前缀 KV 复用")
        if (slotName != null) pruneStaleSlots(slotDir, slotName)

        // ── 本地推理服务器模式（2026-10-05）─────────────────────────────────────
        // 把原先写死的 `--host 127.0.0.1` / `--port` / `-np 1` 改为可配置，并可选追加
        // `--api-key`。默认值（关闭 / 仅本机 / 18787 / 单槽 / 无 key）与改造前**逐字节一致**，
        // 见 [cn.yangrq.weixuan.config.LocalServerPrefs] —— 关掉服务器模式时一个字节都不变。
        //
        // 为什么把「关」也写成显式分支：调用方（EtaApp / GenieXLocalEngine）在旧代码里传的是
        // 常量 DEFAULT_PORT，若这里无条件改用设置端口，等于把参数化的决定权从调用方挪走；
        // 用 serverMode 门控可保证「未开启 = 完全走旧路径」，是这次改动最重要的安全约束。
        val serverMode = LocalSettings.localServerEnabled
        val listenHost = if (serverMode && LocalSettings.localServerLan) "0.0.0.0" else "127.0.0.1"
        val listenPort = if (serverMode) LocalSettings.localServerPort else port
        val slots = if (serverMode) LocalSettings.localServerSlots else LocalServerPrefs.DEFAULT_SLOTS
        // 局域网强制鉴权：ensureLocalServerApiKey 在 lan 且空时会自动生成并落盘。
        val apiKey = if (serverMode) LocalSettings.ensureLocalServerApiKey() else ""
        val apiKeyArgs = if (apiKey.isNotBlank()) listOf("--api-key", apiKey) else emptyList()
        if (serverMode) {
            Log.i(
                TAG,
                "服务器模式已启用：host=$listenHost port=$listenPort slots=$slots " +
                    "apiKey=${if (apiKey.isBlank()) "无（仅本机）" else "已设置"}",
            )
            if (slots > 1) {
                // 明示代价：llama.cpp 的 -np 是「并行槽」，不是「吞吐倍增器」。多槽会按槽数
                // 倍增 KV cache 显存/内存（实测单槽 f16 KV ≈147KB/token），单流速度反而下降。
                Log.w(
                    TAG,
                    "并发槽数 slots=$slots：KV cache 内存按槽数倍增，单流 decode 会下降，" +
                        "总吞吐远达不到线性 $slots 倍；内存吃紧时可能加载失败。个人使用建议 1。",
                )
            }
        }

        // 绑核（默认关）：toybox taskset 的掩码是十六进制、不带 0x 前缀。
        // 掩码非法或设备没有 taskset 时静默不绑 —— 绑核是调参，不该成为启动失败的原因。
        val affinityPrefix = run {
            val mask = LocalSettings.sanitizedCpuMask()
            if (mask.isBlank()) return@run emptyList()
            val taskset = File("/system/bin/taskset")
            if (!taskset.canExecute()) {
                Log.w(TAG, "绑核掩码=$mask 但本机无可用 taskset，已忽略")
                return@run emptyList()
            }
            listOf(taskset.absolutePath, mask)
        }

        val cmd = affinityPrefix + listOf(
            bin.absolutePath,
            "-m", modelPath,
            "--host", listenHost,
            "--port", listenPort.toString(),
            "-c", ctx.toString(),
            "-t", threads.toString(),
            // KV 类型由 LocalMemoryModel 按 GGUF 架构账本决定（优先 f16：HTP 上快 2.5 倍）
            "-ctk", kvType,
            "-ctv", kvType,
            "-fa", "on",
            "-ngl", "99",
            "--no-warmup",
            // KV 前缀复用（2026-09-27，关键优化）：Agent 每轮请求的 system + 31 个工具
            // schema（约 5941 tokens）完全不变，只有历史增量。默认实测 cache_n=1 即全量重算
            // （NPU 254 tok/s 下约 23 秒/轮）。开启后复用公共前缀 KV，让 prefill 只算增量。
            "--cache-reuse", "256",
            // -np：并行槽数（默认 1；服务器模式的并发槽数设置，见上方 serverMode 分支）
            "-np", slots.toString(),
            // ★ 后端锁定（2026-10-02 关键修复）────────────────────────────────────
            // 不传 --device 时，llama.cpp 的 default device selection（src/llama.cpp:184-280）
            // 会把注册表里**所有** GGML_BACKEND_DEVICE_TYPE_GPU 的设备都纳入 model->devices，
            // 并按默认 split_mode=LAYER 依据显存逐层切分。本机 nativeLibraryDir 里同时存在
            // libggml-vulkan-adreno.so（Vulkan0）与 libggml-hexagon-adapter.so（HTP0），
            // 两者都会被注册成 GPU 设备 → 权重被切给两个设备 → 每跨一次设备边界就多一次
            // 主机侧张量拷贝。显式 --device 把设备列表收敛成唯一一个，彻底消除隐性 hybrid。
            // CPU 口味传 "none"：llama.cpp 的特殊值，语义=不启用任何加速设备（纯 CPU）。
        ) + speculativeArgs + mmprojArgs + deviceArgs + slotArgs + apiKeyArgs
        Log.i(TAG, "启动 llama-server（n_threads=$threads）：${cmd.joinToString(" ")}")
        return runCatching {
            val pb = ProcessBuilder(cmd).redirectErrorStream(true)
            // ── 环境变量：全部按口味派生（2026-10-02 重构）─────────────────────────
            // 交叉编译产物无 RPATH：显式指定依赖库搜索路径（nativeLibraryDir 内含全部依赖 .so）
            // 交叉编译产物无 RPATH：显式指定依赖库搜索路径（nativeLibraryDir 内含全部依赖 .so）。
            // 2026-12-03：ggml-hexagon 在子进程里按 soname dlopen `libcdsprpc.so`，而子进程的
            // linker namespace **不允许** 访问 /vendor/lib64（实测报 not accessible），只能加载
            // APK 自带副本。包内副本已改名为 `libcdsprpc_hex.so`（避免 QNN 进程按 soname 误加载），
            // 由 LocalBackend.ensureCdspShim 复制成 `libcdsprpc.so` 放到私有目录再加进搜索路径。
            pb.environment()["LD_LIBRARY_PATH"] = LocalBackend.libraryPath(nativeDir, context)
            // HTP(NPU) 的 DSP 端库搜索路径（Qualcomm 标准变量——缺它 HTP session 打不开：
            // "HTP0 failed to open session ... libggml-htp-v81.so not found"）。
            // 2026-10-02：补上 vendor 侧标准目录兜底（PocketOrca-LLM 的策略），
            // 包内目录仍排第一，不改变「优先用包内 skel」的现有行为。
            pb.environment()["ADSP_LIBRARY_PATH"] = LocalBackend.adspLibraryPath(nativeDir)
            pb.environment()["DSP_LIBRARY_PATH"] = nativeDir
            // ggml 后端插件（2026-10-02 重构，关键）：把**本口味要用的加速插件**显式喂给
            // GGML_BACKEND_PATH。走的是 ggml_backend_load(path) 这条路，只要求插件导出
            // ggml_backend_init，绕开自动扫描对 ggml_backend_score 的门闸——
            // 实测 libggml-vulkan-adreno.so 正是因为缺 score 而被自动扫描静默丢弃，
            // 导致 GPU 一直躺在 APK 里却从未被加载。
            File(nativeDir, backend.dlPlugin).takeIf { it.exists() }?.let {
                pb.environment()["GGML_BACKEND_PATH"] = it.absolutePath
            } ?: Log.w(TAG, "后端插件缺失：${backend.dlPlugin}（口味 ${backend.id} 可能退化为 CPU）")
            // 加速后端插件：Hexagon 适配器桥接 GenieX 预编译的 Hexagon 后端。
            // 注：曾启用 GGML_HEXAGON_OPPOLL=1（忙轮询）。2026-09-27 A/B 实测发现它
            // 反而拖慢整体（decode 10.7 vs 13.8、prefill 65 vs 109）——忙轮询占用 CPU
            // 并干扰 NPU 调度。故不再启用。
            if (backend.requiresHexagonAdapter) {
                File(nativeDir, LocalBackend.HEXAGON_ADAPTER).takeIf { it.exists() }
                    ?.let { pb.environment()["WEIXUAN_HEXAGON_BACKEND"] = it.absolutePath }
                    ?: Log.w(TAG, "Hexagon 适配器插件缺失，NPU 口味可能退化为 CPU")
                // 权重 repack 并行化（2026-10-05）：预编译 HTP 后端的权重重打包是**单线程**的，
                // 2.3GB 权重实测要 ~5.4s，占首次加载的大头。libhex_repack_preload.so 通过
                // LD_PRELOAD 拦截公开 API ggml_backend_tensor_set（零写入预编译 .so），
                // 命中"HTP 权重整张量上传"时用多线程完成同一 tiled 布局转换。
                // 实测：首次加载 8.49s → 5.97s（−29.7%）；输出与基线逐字一致（temperature=0 对照）。
                // 回退：删掉该 .so 即自动失效。
                File(nativeDir, "libhex_repack_preload.so").takeIf { it.exists() }?.let {
                    pb.environment()["LD_PRELOAD"] = it.absolutePath
                    Log.i(TAG, "已启用并行 repack 预加载：${it.absolutePath}")
                }
                // 【已撤销 2026-10-05】曾在此注入 GGML_HEXAGON_OPPOLL=1 / OPQUEUE=64。
                // 撤销原因：初测（~20 token 上下文的空 KV 场景）显示 decode +8.9%，但在**真实长 prompt**
                // 下复测为负优化——同一 900-token prompt：OPPOLL=0 时 prefill 853 t/s / decode 12.81 t/s，
                // OPPOLL=1 时降到 759 t/s / 12.10 t/s（忙轮询占住 CPU 核，拖慢 host 侧给 DSP 备料）。
                // 结论：该开关收益依赖上下文长度、不可靠，不进入默认路径。若将来要重试，
                // 必须用**接近真实 Agent prompt（5k token 级）**做同机背靠背对照。
                //
                // HTP 功耗模式（2026-12-02）：默认不注入 = 上游 default（当前 alias 到 burst，
                // 最高时钟、关闭 DCVS）。用户可在「本地模型 → 运行设置」切换成 balanced 等档位，
                // 用于真机 A/B；未选择时命令行与环境变量与改动前完全一致。
                LocalSettings.hexPowerMode.takeIf { it.isNotBlank() }?.let { mode ->
                    pb.environment()["GGML_HEXAGON_POWER_MODE"] = mode
                    Log.i(TAG, "HTP 功耗模式：$mode")
                }
            }
            val p = pb.start()
            process = p
            // 最近输出环形缓冲（2026-10-02）：llama.cpp 的后端/设备类错误只打在 stdout，
            // 失败时把它带进 lastFailureReason，UI 与 Agent 才能看到真正的原因
            //（如 "invalid device: HTP0" / "no backends are loaded" / "unknown argument"）。
            val tail = ArrayDeque<String>()
            Thread {
                runCatching {
                    p.inputStream.bufferedReader().forEachLine {
                        Log.i(TAG, it)
                        synchronized(tail) {
                            if (tail.size >= 40) tail.removeFirst()
                            tail.addLast(it)
                        }
                    }
                }
            }.apply { isDaemon = true }.start()
            // 等待端口就绪（GB 级模型的 mmap 加载 + HTP 上传需要时间；大模型放宽到 180 秒）
            val readyBudgetMs = if (fileMb > 3000) 180_000L else 90_000L
            val deadline = System.currentTimeMillis() + readyBudgetMs
            while (System.currentTimeMillis() < deadline) {
                if (probe(listenPort)) {
                    // 加载后实测审计（2026-09-30 新增）：预检只是估算，这里用真实可用内存兜底，
                    // 余量不足立即卸载——这是防「加载成功但拖垮系统」这类事故的最后一道防线。
                    val afterMb = readAvailMb()
                    Log.i(
                        TAG,
                        "llama-server 就绪：http://$listenHost:$listenPort/v1" +
                            "（加载后可用 ${afterMb}MB，Δ${plan.availMb - afterMb}MB，" +
                            "其中权重 ${plan.residentMb}MB + KV 估算 ${plan.kvMb}MB）",
                    )
                    if (afterMb < LocalMemoryModel.POST_LOAD_MIN_AVAIL_MB) {
                        runCatching { p.destroy() }
                        process = null
                        return@runCatching fail(
                            "加载后内存审计不通过：可用 ${afterMb}MB < " +
                                "${LocalMemoryModel.POST_LOAD_MIN_AVAIL_MB}MB，已自动卸载防卡死",
                        )
                    }
                    loadState = LoadState.READY
                    activePort = listenPort
                    activeSlotName = slotName
                    // 跨重启恢复系统提示 KV（best-effort）：命中时省掉一段冷 prefill。
                    // 放在置 READY 之前，避免 Agent 立刻发请求把 slot 占住导致 restore 返回 busy。
                    if (slotName != null) slotApi(listenPort, "restore", slotName)
                    lastFailureReason = null
                    // 起后台任务：等到槽里真有 KV 了就把快照落盘，供下次启动恢复（方案 A）
                    if (slotName != null) scheduleSlotSave(listenPort, slotName, slotDir)
                    // 热保护看门狗：**只在服务器模式开启且用户未关闭热保护时**才会真正起协程
                    //（见 ensureThermalWatchdog 开头的两道门控）。未开启服务器模式的用户不会
                    // 走到这里启动任何轮询任务 → 行为与旧版逐字节一致。
                    ensureThermalWatchdog(context, modelPath, port)
                    // 保活加固（2026-10-05）：**只在服务器模式开启时**才会真正动作
                    //（前台服务 + 克制 wakelock + 看门狗 + root 加固）。门控在
                    // LocalServerKeepAlive.onEngineReady 第一行；未开启服务器模式的用户
                    // 不写键、不起服务、不持锁、不起协程 → 行为逐字节不变。
                    LocalServerKeepAlive.onEngineReady(context.applicationContext, modelPath, listenPort)
                    return@runCatching true
                }
                if (!p.isAlive) {
                    return@runCatching fail(
                        "llama-server 进程提前退出（口味 ${backend.id}，多为后端/设备初始化失败）：" +
                            tailText(tail),
                        retryOtherBackend = true,
                    )
                }
                Thread.sleep(500)
            }
            fail(
                "llama-server 就绪超时（${readyBudgetMs / 1000} 秒），可能仍在加载或后端挂起" +
                    "｜健康探测：${lastProbeError.get().ifBlank { "无响应" }}" +
                    tailText(tail),
                retryOtherBackend = true,
            )
        }.getOrElse {
            fail("llama-server 启动失败：${it.message}", retryOtherBackend = true)
        }
    }

    fun stop() {
        // 先把当前 slot 的 KV 落盘，供下次启动恢复（best-effort）。
        // 注意这不是唯一时机——后台还有轮询保存任务（方案 A），因为日常使用根本不会走到 stop()。
        slotSaveJob?.cancel()
        slotSaveJob = null
        val name = activeSlotName
        if (name != null && process?.isAlive == true) slotApi(activePort, "save", name)
        runCatching { process?.destroy() }
        process = null
        activePort = -1
        activeSlotName = null
        loadState = LoadState.IDLE
        lastFailureReason = null
        activeBackend = null
        lastFailureRetryable = false
        // 保活解除（2026-10-05）：引擎已停 → 收起前台服务、释放唤醒锁、停看门狗，并解除「武装」
        //（避免看门狗把用户/热断路器**有意停掉**的引擎又拉回来）。未开启服务器模式时本调用是 no-op。
        LocalServerKeepAlive.onEngineStopped()
    }

    /** 把子进程最近的输出压成一行，供失败原因里携带（最多 6 行，避免刷爆 UI）。 */
    private fun tailText(tail: ArrayDeque<String>): String {
        val lines = synchronized(tail) { tail.toList() }
        if (lines.isEmpty()) return ""
        val picked = lines.takeLast(6).joinToString(" ｜ ") { it.trim().take(160) }
        return "｜最近输出：$picked"
    }

    /**
     * 调 server 的 slot 存取接口。
     *
     * **协议要点（全部源码取证，别按直觉写）**：
     * - `action` 走**查询串**：`POST /slots/0?action=save|restore|erase`
     *   （server-context.cpp:4791-4797 按 `req.get_param("action")` 分发）；
     * - **文件名必须在 JSON body 里**：`{"filename":"..."}`
     *   （server-context.cpp:5292-5293 `json::parse(req.body)` + `request_data.at("filename")`）；
     *   把 filename 放查询串或发空 body 会 **HTTP 500**（实测报
     *   "attempting to parse an empty input"）；
     * - 文件名要过 `fs_validate_filename(filename, allow_subdirs=false)`（common.cpp:825），
     *   必须非空、≤255 字符、合法 UTF-8、不含路径分隔符，所以"模型指纹"只取十六进制；
     * - 未用 `--slot-save-path` 启动时会回 `This server does not support slots action`。
     *
     * **一律 best-effort**：失败只记日志，绝不影响推理。
     * `restore` 失败是常态（首跑没有缓存文件、或上次是强杀没来得及保存），完全正常。
     * slot 正在处理请求时会返回 busy——所以 restore 要尽量在 READY 之前做完。
     */
    private fun slotApi(port: Int, action: String, filename: String): String? {
        if (port <= 0) return null
        return runCatching {
            val conn = (URL("http://127.0.0.1:$port/slots/0?action=$action").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 3000
                // save 要把整个 KV 落盘（可能上 GB），读超时给宽一点
                readTimeout = 120_000
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
            }
            val body = "{\"filename\":\"$filename\"}".toByteArray(Charsets.UTF_8)
            conn.setFixedLengthStreamingMode(body.size)
            conn.outputStream.use { it.write(body) }
            val code = conn.responseCode
            val text = runCatching {
                (if (code == 200) conn.inputStream else conn.errorStream)?.bufferedReader()?.readText()
            }.getOrNull().orEmpty()
            conn.disconnect()
            Log.i(TAG, "slot $action($filename) → HTTP $code${if (code == 200) " ${text.take(160)}" else "：${text.take(160)}"}")
            if (code == 200) text else null
        }.getOrElse {
            Log.w(TAG, "slot $action 调用失败（忽略）：${it.message}")
            null
        }
    }

    /**
     * 后台轮询保存 slot 快照（方案 A）。整个进程生命周期只成功存一次。
     *
     * 判定「槽里有货」用的是 save 响应里的 `n_saved`，不依赖 `--slots` 端点
     * （那个端点需要额外 `--slots` 开关，server 会明确拒绝未开启的请求）。
     */
    private fun scheduleSlotSave(port: Int, slotName: String, slotDir: File) {
        slotSaveJob?.cancel()
        // 2026-12-02 功耗修复（按收益排序的第一项）：**写盘前按体积闸门**。
        // 旧逻辑是「先 save 再判断 n_written > SLOT_MAX_BYTES 就删」——8k 上下文 f16 KV ≈1.2GB，
        // 等于每次冷启动都完整写一遍再删掉，纯属拿闪存带宽和电量换 0 收益。
        // 现在用 f16 实测值估算，超过上限直接跳过；跨重启前缀复用只在装得下时才做。
        val estimatedBytes = activeContextSize.toLong() * SLOT_BYTES_PER_TOKEN
        if (estimatedBytes > SLOT_MAX_BYTES) {
            Log.i(
                TAG,
                "跳过 slot 快照：估算 ${estimatedBytes / 1048576}MB > 上限 ${SLOT_MAX_BYTES / 1048576}MB" +
                    "（写盘成本高于省下的 prefill，不再做无效写入）",
            )
            return
        }
        slotSaveJob = slotScope.launch {
            // 先等一会儿，让 Agent 有机会发出第一轮请求（首轮之后槽里才有 System Prompt 的 KV）
            delay(20_000)
            var attempt = 1
            while (attempt <= 8 && process?.isAlive == true && isRunning()) {
                val resp = slotApi(port, "save", slotName)
                if (resp != null) {
                    val nSaved = Regex("\"n_saved\"\\s*:\\s*(\\d+)").find(resp)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
                    val nWritten = Regex("\"n_written\"\\s*:\\s*(\\d+)").find(resp)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
                    if (nSaved > 0 && nWritten > 0) {
                        if (nWritten > SLOT_MAX_BYTES) {
                            // 太大就不留：写都写了，但不该长期占盘
                            Log.w(TAG, "slot 快照 ${nWritten / 1048576}MB 超过上限 ${SLOT_MAX_BYTES / 1048576}MB，删除不留")
                            runCatching { File(slotDir, slotName).delete() }
                        } else {
                            Log.i(
                                TAG,
                                "slot 快照已保存：$nSaved tokens / ${nWritten / 1024}KB" +
                                    "（下次启动可省去这段前缀的 prefill），耗时 ${attempt} 次轮询",
                            )
                        }
                        return@launch
                    }
                    Log.i(TAG, "slot 还是空的（n_saved=$nSaved），第 $attempt 次轮询后再试")
                }
                attempt++
                // 退避轮询（2026-12-02）：固定 15s×20 次等于冷启动后持续 5 分钟周期性唤醒 CPU。
                // 改成 20s→40s→80s→120s 封顶，最多 8 次，总等待窗口相近但唤醒次数减半以上。
                delay(minOf(20_000L shl (attempt - 1), 120_000L))
            }
            Log.i(TAG, "slot 快照放弃：轮询 ${attempt - 1} 次仍未拿到非空槽（引擎已停或始终无请求）")
        }
    }

    /**
     * 删掉非当前模型的 slot 缓存，避免换模型后无限占盘。
     *
     * 注意量级：实测 KV ≈ **147 KB/token**（f16），所以 8k 的 Agent 系统提示对应
     * **~1.2GB** 的 slot 文件。这里是磁盘占用的唯一闸门，必须把目录里所有非当前文件都清掉
     * （不能只匹配 `slot_` 前缀，否则手写/试探留下的文件会一直躺着）。
     */
    private fun pruneStaleSlots(slotDir: File, keep: String) {
        runCatching {
            slotDir.listFiles { f -> f.isFile && f.name != keep }?.forEach { f ->
                Log.i(TAG, "清理过期 slot 缓存：${f.name}（${f.length() / 1048576}MB）")
                f.delete()
            }
        }
    }

    // ══════════════════════════════════════════════════════════════════════════
    //  热断路器 / 功耗与热保护（服务器模式专用，2026-10-05）
    // ══════════════════════════════════════════════════════════════════════════
    //
    // 与「聊天」相比，服务器模式是**持续负载**：模型常驻内存、请求随时可能进来（甚至被
    // 同 WiFi 设备连续打），更容易把 SoC 顶到高温。这里用一个**迟滞**热断路器兜底：
    // 温度 > 暂停阈值(默认 85°C) → 卸载模型（stop）立刻止热；温度 < 恢复阈值(默认 70°C)
    // → 用上次的模型路径重新拉起引擎。两阈值之间是死区，杜绝阈值附近反复开关。
    //
    // ★ 只在服务器模式开启（LocalSettings.localServerEnabled）且热保护开关开启时才启动 ★
    //   未开启服务器模式的用户不会启动任何轮询协程，行为与今天一字节不变。

    /** 热断路器状态：正常 / 已因高温暂停。暴露给 UI 展示。 */
    enum class ThermalGuardState { NORMAL, PAUSED_HOT }

    private const val THERMAL_TAG = "LlamaThermalGuard"

    /** 看门狗采样间隔（~15 秒）。 */
    private const val THERMAL_POLL_MS = 15_000L

    @Volatile
    var thermalGuardState: ThermalGuardState = ThermalGuardState.NORMAL
        private set

    /** 最近一次采样到的 SoC 温度（°C），0f 表示未知/读取失败。 */
    @Volatile
    var lastTemperatureC: Float = 0f
        private set

    private val _thermalGuardStateFlow = MutableStateFlow(ThermalGuardState.NORMAL)

    /** 供 Compose 收集的断路器状态流（UI 展示「正常 / 已暂停因高温」）。 */
    val thermalGuardStateFlow: StateFlow<ThermalGuardState> = _thermalGuardStateFlow.asStateFlow()

    /**
     * 看门狗专用应用级 scope。
     *
     * 复用「对象级长生命周期 scope」这一既有模式（与本文件的 [slotScope] 一致），
     * **不新建 Service**；之所以不复用 [slotScope]，是因为 [stop] 会取消 [slotSaveJob]，
     * 而断路器自己会调用 stop()（暂停），必须把看门狗与 slot 保存任务的生命周期解耦。
     */
    private val thermalScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var thermalJob: Job? = null

    /** 记录最近一次成功加载的模型路径/端口，供断路器「恢复」时重新拉起引擎。 */
    @Volatile
    private var lastModelPath: String? = null
    @Volatile
    private var lastStartPort: Int = -1

    private fun setThermalState(state: ThermalGuardState) {
        if (thermalGuardState != state) {
            Log.i(THERMAL_TAG, "断路器状态：$thermalGuardState → $state")
        }
        thermalGuardState = state
        _thermalGuardStateFlow.value = state
    }

    /**
     * 读 SoC 温度（°C）。**复用** [LocalResourceGuard] 的既有实现（读 `/sys/class/thermal`
     * 下 cpu/cpullc、gpu、npu 等 thermal zone，已剔除 trip-point 假温度与越界读数）。
     * 读取失败/无有效传感器时返回 0f —— 「宁可不保护，也不能因探测异常把服务停掉」。
     */
    private fun readSocTemperatureC(): Float =
        runCatching { LocalResourceGuard().maxTemperatureC() }.getOrDefault(0f)

    /**
     * 启动热保护看门狗（幂等）。**两道门控**：①服务器模式必须开启；②热保护开关必须开启。
     * 任一不满足直接返回，绝不启动协程 —— 这是「未开启该功能的用户行为一字节不变」的保证。
     */
    private fun ensureThermalWatchdog(context: Context, modelPath: String, port: Int) {
        lastModelPath = modelPath
        lastStartPort = port
        if (!LocalSettings.localServerEnabled) return          // 门控①：服务器模式
        val appCtx = context.applicationContext
        if (!LocalServerPrefs.thermalGuardEnabled(appCtx)) return // 门控②：热保护开关
        if (thermalJob?.isActive == true) return               // 已在运行，勿重复启动
        val path = modelPath
        thermalJob = thermalScope.launch {
            Log.i(
                THERMAL_TAG,
                "热保护看门狗已启动（每 ${THERMAL_POLL_MS / 1000}s 采样；" +
                    "暂停 ${LocalServerPrefs.tempPauseC(appCtx)}°C / 恢复 ${LocalServerPrefs.tempResumeC(appCtx)}°C）",
            )
            while (isActive) {
                delay(THERMAL_POLL_MS)
                // 运行期门控：用户随时可能在设置页关掉服务器模式或热保护 → 立刻退出，不留后台任务
                if (!LocalSettings.localServerEnabled || !LocalServerPrefs.thermalGuardEnabled(appCtx)) {
                    Log.i(THERMAL_TAG, "服务器模式/热保护已关闭，看门狗退出")
                    break
                }
                val pauseC = LocalServerPrefs.tempPauseC(appCtx)
                val resumeC = LocalServerPrefs.tempResumeC(appCtx)
                val temp = readSocTemperatureC()
                lastTemperatureC = temp

                if (temp <= 0f) {
                    // ★ 温度读取失败 → **不动作**：宁可不保护，也不能因探测异常把服务停掉。
                    Log.w(THERMAL_TAG, "温度读取失败（temp=$temp），本轮不动作")
                    continue
                }

                when (thermalGuardState) {
                    ThermalGuardState.NORMAL -> {
                        // 引擎已不在运行（用户手动停止/加载失败）→ 看门狗收工，避免"复活"用户停掉的服务
                        if (!isRunning()) {
                            Log.i(THERMAL_TAG, "引擎未运行，看门狗退出")
                            break
                        }
                        // 迟滞上沿：严格高于暂停阈值才暂停
                        if (temp > pauseC) {
                            Log.w(
                                THERMAL_TAG,
                                "温度保护：已暂停本地推理服务（${temp.toInt()}°C > ${pauseC}°C），" +
                                    "降至 ${resumeC}°C 以下自动恢复",
                            )
                            setThermalState(ThermalGuardState.PAUSED_HOT)
                            stop() // 卸载模型止热（注意：stop 不会取消本看门狗）
                        }
                    }
                    ThermalGuardState.PAUSED_HOT -> {
                        // 迟滞下沿：严格低于恢复阈值才恢复
                        if (temp < resumeC) {
                            Log.i(THERMAL_TAG, "温度保护：已恢复本地推理服务（${temp.toInt()}°C < ${resumeC}°C）")
                            setThermalState(ThermalGuardState.NORMAL)
                            val ok = runCatching { start(appCtx, path, lastStartPort) }
                                .getOrElse {
                                    Log.e(THERMAL_TAG, "温度恢复后重新拉起引擎失败：${it.message}")
                                    false
                                }
                            if (!ok) {
                                Log.w(THERMAL_TAG, "恢复未成功（loadState=$loadState）：待下轮温度仍低时重试")
                                setThermalState(ThermalGuardState.PAUSED_HOT)
                            }
                        }
                    }
                }
            }
        }
    }

    private val lastProbeError = java.util.concurrent.atomic.AtomicReference("")

    /**
     * 就绪探测（2026-12-03 改为裸 Socket）。
     *
     * 旧实现用 [HttpURLConnection] 访问 `/health`，实测出现过「llama-server 已打印
     * model loaded + listening，探测连续 90 秒全失败 → 判成就绪超时」的假阴性；
     * 同一时刻宿主机 `curl` 该端口返回 200，说明问题在客户端这一侧（连接复用/代理/DNS 策略）。
     * 这里手写一行 HTTP 请求，只关心状态码，避免任何连接池与代理介入。
     */
    private fun probe(port: Int): Boolean {
        val socket = java.net.Socket()
        return try {
            socket.connect(java.net.InetSocketAddress("127.0.0.1", port), 500)
            socket.soTimeout = 800
            socket.getOutputStream().apply {
                write(
                    ("GET /health HTTP/1.1\r\n" +
                        "Host: 127.0.0.1:$port\r\n" +
                        "Connection: close\r\n\r\n").toByteArray()
                )
                flush()
            }
            val statusLine = socket.getInputStream().bufferedReader().readLine().orEmpty()
            // 形如 "HTTP/1.1 200 OK"；加载中 llama-server 会返回 503。
            val code = statusLine.split(' ').getOrNull(1)?.toIntOrNull()
            if (code == 200) {
                true
            } else {
                lastProbeError.set(statusLine.ifBlank { "空响应" })
                false
            }
        } catch (error: Exception) {
            lastProbeError.set("${error.javaClass.simpleName}: ${error.message}")
            false
        } finally {
            runCatching { socket.close() }
        }
    }
}
