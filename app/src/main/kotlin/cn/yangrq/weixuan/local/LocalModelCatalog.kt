package cn.yangrq.weixuan.local

import android.app.DownloadManager
import android.content.Context
import android.net.Uri
import android.util.Log
import java.io.File

/**
 * 可一键下载的内置模型（GGUF）——「模型市场」数据源。
 *
 * 全部落在 App 专属外部目录 `getExternalFilesDir()/models`（无需存储权限，且是真实文件路径，
 * 可直接交给 GenieX 加载；推理与数据全部留在端侧）。
 *
 * 下载走系统 [DownloadManager]：由系统负责后台保活、断点续传、通知栏进度与失败重试——
 * 大模型（10~20GB）用 App 内自建线程下载极易被后台限制/杀进程，这是实测「下载不动」的主因之一。
 *
 * 条目文件名与体积均经 hf-mirror API 实测核实（`/api/models/<repo>/tree/main`）。
 */
data class LocalCatalogModel(
    val id: String,
    val title: String,
    /**
     * 一行标语：市场列表里**只显示这一句**（≤ 18 字）。
     *
     * 2026-12-03 拆分的理由：原来把整段介绍塞进 `summary`，列表行会撑成 4~6 行、
     * 满屏长句，模型之间反而看不出差别。列表要的是「一眼分清」，细节留给详情弹窗。
     */
    val tagline: String = "",
    /** 详情说明：完整介绍，只在「模型详情」弹窗里显示。 */
    val summary: String,
    val fileName: String,
    val sizeMb: Long,
    val urls: List<String>,
    val tier: ModelTier = ModelTier.MAIN,
    /** 主推模型：市场页顶部单独一张大卡展示，不再重复出现在分层列表里。 */
    val recommended: Boolean = false,
    /**
     * 多模态视觉塔（**伴生文件**，2026-10-04 新增）。
     *
     * 视觉模型（Qwen3-VL / Gemma-3 等）需要两个文件：语言模型 + CLIP 视觉塔。
     * 运行时靠 `LlamaServerProcess` 的 stem() 规则配对 ——
     * 把两侧文件名的量化后缀（`-Q4_K_M` / `-Q8_0` / `-F16` …）去掉后互相前缀匹配即视为一对。
     * 所以伴生文件名必须与主模型名同源（例：`Qwen3VL-4B-Instruct-Q4_K_M.gguf`
     * ↔ `mmproj-Qwen3VL-4B-Instruct-Q8_0.gguf`）。**多个 VL 模型可共存，不会串配。**
     */
    val companionFileName: String? = null,
    val companionSizeMb: Long = 0,
    val companionUrls: List<String> = emptyList(),
    /** 该模型是否具备视觉能力（决定市场页是否打「多模态」标）。 */
    val multimodal: Boolean = false,
) {
    /** 记录用：以 MB 表示的目标体积。 */
    val sizeBytes: Long get() = sizeMb * 1024L * 1024L

    /** 主模型 + 伴生文件的合计体积（MB）。 */
    val totalSizeMb: Long get() = sizeMb + companionSizeMb
}

/** 模型市场分层（轻量 / 主力 / 高阶）。 */
enum class ModelTier(val label: String) {
    /** **3B 以下**：响应最快、内存占用最小，适合快速问答与轻量任务。 */
    DRAFT("轻量级 · 3B 以下"),

    /** **3B ~ 4B**：日常系统级 Agent 的推荐区间，速度与工具调用能力平衡。 */
    MAIN("主力 · 3B ~ 4B"),

    /**
     * **4B 以上**：复杂多步任务、质量优先。
     *
     * 需要约 6GB 可用内存，16GB 机型建议先清理后台再加载。
     */
    FLAGSHIP("高阶 · 4B 以上"),
}

data class ModelDownloadStatus(
    val state: DownloadState,
    val downloadedBytes: Long,
    val totalBytes: Long,
    val reason: Int = 0,
) {
    val progress: Float
        get() = if (totalBytes > 0) (downloadedBytes.toFloat() / totalBytes).coerceIn(0f, 1f) else 0f
}

enum class DownloadState { NONE, PENDING, RUNNING, PAUSED, SUCCEEDED, FAILED }

object LocalModelCatalog {

    private const val TAG = "EtaLocalModelCatalog"
    private const val MODEL_DIR = "models"

    private const val MS = "https://modelscope.cn/models/unsloth"
    private const val HF = "https://hf-mirror.com/unsloth"

    /** hf-mirror 根（实测可从国内/沙箱直连，huggingface.co 直连会超时）。 */
    private const val HF_BASE = "https://hf-mirror.com"

    private fun links(repo: String, file: String): List<String> = listOf(
        "$HF/$repo/resolve/main/$file",
        "$MS/$repo/resolve/master/$file",
    )

    /**
     * 第三方作者（非 unsloth）的 GGUF 直链。
     *
     * 注意：`enqueue` 只用 `urls.first()`，所以第三方源必须把 hf-mirror 排第一。
     * 现用于 Spark（XHToken）/ Qwen3-VL（Qwen 官方仓库）等非 unsloth 条目。
     */
    private fun linksFrom(owner: String, repo: String, file: String): List<String> =
        listOf("$HF_BASE/$owner/$repo/resolve/main/$file")

    /**
     * 市场条目（2026-12-03 精简为 9 个）。
     *
     * 清理原则：同一能力只留**最新一代里最能打的那一支**。
     * 下线的是被同门新一代直接取代、或对本机 Agent 场景没有价值的条目：
     *  · Qwen2.5 1.5B/3B/7B → 已被 Qwen3 / Qwen3.5 全代取代（工具调用与中文都更强）
     *  · Llama-3.2-3B、Phi-4-mini、Gemma-3 1B/4B → 上一代通用小模型，工具调用明显弱于 Qwen3-4B
     *  · InternLM2.5-7B → 上一代 7B，中文工具调用被 Qwen3-8B 覆盖
     *  · DeepSeek-R1-Distill 1.5B/7B → 蒸馏推理模型，函数调用能力弱，已由 R1-0528-Qwen3-8B 取代
     * 保留下线的用户本地文件不受影响：本地模型页按文件扫描，不依赖本目录。
     */
    val MODELS: List<LocalCatalogModel> = listOf(
        // ══ 主推 ═════════════════════════════════════════════════════
        // 为什么置顶：本机实测 17.4 t/s（Qwen3-4B 14.6 t/s），且 5140 token 的 Agent prompt
        // 下全注意力模型会掉到 7 t/s 量级，滑窗方案几乎不衰减 —— 端侧 Agent 的真实瓶颈是
        // 「长 prompt + 多轮工具调用」，不是短问答的首字速度。
        LocalCatalogModel(
            id = "spark-x2.5-4b-q4km",
            title = "Spark-X2.5-4B · Q4_K_M",
            tagline = "工具调用专用 · 长上下文不减速",
            summary = "Agent 专用模型（原厂适配 Codex / Claude Code / OpenClaw 等 harness）。" +
                "滑动窗口注意力（窗口 512）让长上下文 decode 几乎不衰减：本机实测 17.4 t/s，" +
                "比 Qwen3-4B 的 14.6 t/s 快约 19%；在 5140 token 的 Agent prompt 下优势更大，" +
                "全注意力模型会掉到 7 t/s 量级。36 层、原生 1M 上下文，纯文本、无视觉。" +
                "推荐搭配「高性能」HTP 功耗模式使用。",
            fileName = "Spark-X2.5-4B-Q4_K_M.gguf",
            sizeMb = 2480,
            urls = linksFrom("XHToken", "Spark-X2.5-4B-GGUF", "Spark-X2.5-4B-Q4_K_M.gguf") +
                // modelscope 备份必须用 XHToken 命名空间：$MS 已含 "unsloth" 前缀，
                // 拼出来会是 unsloth/XHToken/... 的非法路径（实测 404）。
                listOf("https://modelscope.cn/models/XHToken/Spark-X2.5-4B-GGUF/resolve/master/Spark-X2.5-4B-Q4_K_M.gguf"),
            tier = ModelTier.MAIN,
            recommended = true,
        ),
        // ══ 主力 · 3B ~ 4B（日常 Agent 的推荐区间） ══════════════════════
        LocalCatalogModel(
            id = "qwen3-4b-q4km",
            title = "Qwen3-4B · Q4_K_M",
            tagline = "通用均衡 · 工具调用准确率最高",
            summary = "4B 均衡档。工具调用准确率实测 80%+，是本地 Agent 里最稳的通用选择；" +
                "全注意力长上下文下 decode 会随 prompt 变长明显衰减（5140 token 时约 7 t/s），" +
                "需要长 prompt 多轮任务时优先选 Spark。",
            fileName = "Qwen3-4B-Q4_K_M.gguf",
            sizeMb = 2382,
            urls = links("Qwen3-4B-GGUF", "Qwen3-4B-Q4_K_M.gguf"),
            tier = ModelTier.MAIN,
        ),
        LocalCatalogModel(
            id = "qwen3-vl-4b-instruct-q4km",
            title = "Qwen3-VL-4B-Instruct · Q4_K_M",
            tagline = "能看图 · 截图理解与图片问答",
            summary = "多模态：截图理解、界面识别、图片问答，市场里唯一带视觉塔的条目。" +
                "视觉塔是独立伴生文件（0.43GB），必须与主模型配对加载。" +
                "注意：HTP 上带截图的请求曾出现 abort/挂死，读屏仍建议走 UI 节点树。",
            fileName = "Qwen3VL-4B-Instruct-Q4_K_M.gguf",
            sizeMb = 2381,
            urls = linksFrom("Qwen", "Qwen3-VL-4B-Instruct-GGUF", "Qwen3VL-4B-Instruct-Q4_K_M.gguf"),
            // 视觉塔必须与主模型同源命名：stem() 去掉量化后缀后两侧都是
            // "Qwen3VL-4B-Instruct" → 配对成功（这正是本机在用的那套命名）。
            companionFileName = "mmproj-Qwen3VL-4B-Instruct-Q8_0.gguf",
            companionSizeMb = 432,
            companionUrls = linksFrom(
                "Qwen", "Qwen3-VL-4B-Instruct-GGUF", "mmproj-Qwen3VL-4B-Instruct-Q8_0.gguf",
            ),
            multimodal = true,
            tier = ModelTier.MAIN,
        ),
        // Qwen3.5 系必须用 unsloth 的 **-MTP- 仓库** ——
        // 普通仓库的 GGUF 没有 MTP 头，MTP 仓库多出一个 blk.32.nextn.* 头块
        // （eh_proj / enorm / hnorm / shared_head_norm），正是 draft-mtp 投机解码要加载的 MTP 头。
        LocalCatalogModel(
            id = "qwen3.5-4b-mtp-q4km",
            title = "Qwen3.5-4B · Q4_K_M（MTP）",
            tagline = "混合架构 · 带 MTP 投机头",
            summary = "Qwen3.5 混合架构（24 层 SSM 增强注意力 + 8 层标准注意力）。GGUF 含 MTP 头" +
                "（nextn 块），可启用 draft-mtp 投机解码；HTP 后端已注册 op_gated_delta_net / " +
                "op_ssm_conv 算子。同代 SoC 第三方实测 MTP 档 18.9 t/s。" +
                "⚠️ 本机未实测，如遇加载失败请回报 issue。",
            fileName = "Qwen3.5-4B-Q4_K_M.gguf",
            sizeMb = 2704,
            urls = links("Qwen3.5-4B-MTP-GGUF", "Qwen3.5-4B-Q4_K_M.gguf"),
            tier = ModelTier.MAIN,
        ),
        // ══ 轻量级 · 3B 以下 ═════════════════════════════════════════════
        LocalCatalogModel(
            id = "qwen3-1.7b-q4km",
            title = "Qwen3-1.7B · Q4_K_M",
            tagline = "轻量对话 · 速度与可用性兼顾",
            summary = "1.7B 思考型小模型；轻量对话与简单指令够用，内存占用小、响应快。" +
                "不适合多步 GUI 任务（工具选对率明显低于 4B 档）。",
            fileName = "Qwen3-1.7B-Q4_K_M.gguf",
            sizeMb = 1056,
            urls = links("Qwen3-1.7B-GGUF", "Qwen3-1.7B-Q4_K_M.gguf"),
            tier = ModelTier.DRAFT,
        ),
        LocalCatalogModel(
            id = "qwen3-0.6b-q4km",
            title = "Qwen3-0.6B · Q4_K_M",
            tagline = "最小体积 · 快速试用",
            summary = "378MB 极轻量模型；响应最快、内存占用最小，适合验证链路是否跑通，" +
                "或只做简短问答。不具备实用的工具调用能力。",
            fileName = "Qwen3-0.6B-Q4_K_M.gguf",
            sizeMb = 378,
            urls = links("Qwen3-0.6B-GGUF", "Qwen3-0.6B-Q4_K_M.gguf"),
            tier = ModelTier.DRAFT,
        ),
        // ══ 高阶 · 4B 以上（质量优先，需 6GB 级可用内存） ══════════════════
        LocalCatalogModel(
            id = "qwen3-8b-q4km",
            title = "Qwen3-8B · Q4_K_M",
            tagline = "质量优先 · 工具与中文都稳",
            summary = "Qwen3 8B；工具调用与中文表现稳，是 8B 档最均衡的一支。" +
                "需要约 6GB 可用内存，16GB 机型建议先清理后台再加载。",
            fileName = "Qwen3-8B-Q4_K_M.gguf",
            sizeMb = 4795,
            urls = links("Qwen3-8B-GGUF", "Qwen3-8B-Q4_K_M.gguf"),
            tier = ModelTier.FLAGSHIP,
        ),
        LocalCatalogModel(
            id = "deepseek-r1-0528-qwen3-8b-q4km",
            title = "DeepSeek-R1-0528-Qwen3-8B · Q4_K_M",
            tagline = "复杂推理 · 多步任务优先",
            summary = "8B 档推理力最强的一支；适合需要仔细推理的复杂问题与多步任务。" +
                "思考链会让首字与总耗时显著变长，日常操作手机不建议选它。",
            fileName = "DeepSeek-R1-0528-Qwen3-8B-Q4_K_M.gguf",
            sizeMb = 4794,
            urls = links("DeepSeek-R1-0528-Qwen3-8B-GGUF", "DeepSeek-R1-0528-Qwen3-8B-Q4_K_M.gguf"),
            tier = ModelTier.FLAGSHIP,
        ),
        LocalCatalogModel(
            id = "qwen3.5-9b-mtp-q4km",
            title = "Qwen3.5-9B · Q4_K_M（MTP）",
            tagline = "高阶混合架构 · 适合大内存机型",
            summary = "Qwen3.5 9B 混合架构（24 层 SSM 增强注意力 + 8 层标准注意力），含 MTP 头" +
                "（nextn 块）可启用 draft-mtp 投机解码。需约 6GB 可用内存。" +
                "⚠️ 本机未实测，如遇加载失败请回报 issue。",
            fileName = "Qwen3.5-9B-Q4_K_M.gguf",
            sizeMb = 5597,
            urls = links("Qwen3.5-9B-MTP-GGUF", "Qwen3.5-9B-Q4_K_M.gguf"),
            tier = ModelTier.FLAGSHIP,
        ),
        // ── 已下架条目（勿再加回）──────────────────────────────────────
        // · Qwen3-30B-A3B（MoE，17.7GB）：本机实测 MoE 流式不可行——专家扫描范围不受
        //   --ubatch 控制，长 prompt 每轮触达近乎全部专家，实测 139GB 读取 / 0 token；
        //   且体积远超可用内存。MoE 引擎已从代码中移除，保留条目即虚假宣传。
        // · MiMo-V2.6-Distill-Qwen-9B：线性注意力（32 层里 24 层无 KV），而 HTP 算子白名单
        //   没有 GATED_DELTA_NET / SSM_CONV / SSM_SCAN —— **NPU 结构性接不住**，
        //   只能落 CPU（慢到不可用）。虽 KV 极省，仍不属可用模型。
        // · Qwen2.5 全系 / Llama-3.2-3B / Phi-4-mini / Gemma-3 1B·4B / InternLM2.5-7B /
        //   DeepSeek-R1-Distill 1.5B·7B：2026-12-03 精简下线（被同门新一代取代）。
        // 许可证：Qwen 系 Apache-2.0，DeepSeek-R1 蒸馏 MIT，Spark Apache-2.0 ——
        //   均只提供**下载链接**，不随本仓库分发模型权重。
    )
    fun find(id: String): LocalCatalogModel? = MODELS.firstOrNull { it.id == id }

    /** 按落盘文件名反查目录条目：磁盘上可能还有用户自己导入的 gguf，查不到就返回 null。 */
    fun findByFileName(fileName: String): LocalCatalogModel? =
        MODELS.firstOrNull { it.fileName.equals(fileName, ignoreCase = true) }

    fun modelsDir(context: Context): File {
        val base = context.getExternalFilesDir(null) ?: context.filesDir
        return File(base, MODEL_DIR).apply { if (!exists()) mkdirs() }
    }

    /**
     * 模型实际存放位置：**内部存储优先**（2026-09-30）。
     *
     * 为什么：外部目录 `/storage/emulated/...` 是 **FUSE**。BMoe 引擎在该路径上
     * `O_DIRECT` 打开成功但读到错误数据 → 自动回退 buffered I/O → 专家读全走页缓存
     * → 每 token 数百次大缺页（BMoe 官方基准：页缓存 314~1894 次 vs O_DIRECT 6~10 次，
     * 同内核下 0.948 → 0.156 s/tok）。实测后果：13.4GB 的 MoE 加载被拖过桥的 180 秒
     * 预算 → 返回 503 → Agent 进入「模型请求暂时中断，N 秒后重试」链，同时整机卡。
     * 内部目录 `filesDir/models` 是**原生 f2fs**，O_DIRECT 可用。
     * 迁移由 [LocalSettings.migrateModelsToInternal] 完成（走 /data/media 别名 rename，
     * 同分区瞬时）；无 root 时静默退回外部目录，功能不受影响，只是慢。
     */
    fun localFile(context: Context, model: LocalCatalogModel): File {
        val internal = File(LocalSettings.internalModelsDir(context), model.fileName)
        if (internal.isFile && internal.length() > 0) return internal
        return File(modelsDir(context), model.fileName)
    }

    fun isDownloaded(context: Context, model: LocalCatalogModel): Boolean {
        if (!localFile(context, model).let { it.exists() && it.length() > 0 }) return false
        // 多模态模型：视觉塔也必须在位，否则引擎会退化成纯文本（用户以为"图片识别坏了"）。
        val companion = model.companionFileName ?: return true
        val internal = File(LocalSettings.internalModelsDir(context), companion)
        if (internal.isFile && internal.length() > 0) return true
        return File(modelsDir(context), companion).let { it.isFile && it.length() > 0 }
    }

    /** 伴生文件（视觉塔）在 DownloadManager 里的独立记录键。 */
    fun companionKey(model: LocalCatalogModel): String = "${model.id}#mmproj"

    /** 已下载模型列表：内部 + 外部合并，同名以内部为准（内部优先）。 */
    fun downloadedFiles(context: Context, catalogOnly: Boolean = false): List<File> {
        val catalogNames = MODELS.map { it.fileName }.toSet()
        val internal = LocalSettings.internalModelsDir(context).listFiles().orEmpty()
            .filter { it.isFile && it.name.endsWith(".gguf", ignoreCase = true) }
        val internalNames = internal.map { it.name }.toSet()
        val external = modelsDir(context).listFiles().orEmpty()
            .filter { it.isFile && it.name.endsWith(".gguf", ignoreCase = true) }
            .filter { it.name !in internalNames }
        return (internal + external)
            // 视觉塔（mmproj-*.gguf）是主模型的**伴生文件**，不是可加载模型。
            // 不过滤的话它会被当成一个模型列出，用户点「加载」必然失败（它是 CLIP 塔，不是语言模型）。
            // 2026-10-04 修正：装了 Qwen3-VL / Gemma-3 这类多模态模型的用户都会踩到。
            .filter { !it.name.startsWith("mmproj-", ignoreCase = true) }
            .filter { !catalogOnly || it.name in catalogNames }
            .sortedBy { it.name }
    }

    // ---------------------------------------------------------------- 下载

    /** 把模型交给系统 DownloadManager 下载（后台保活 + 断点续传），进度由 [ModelDownloadService] 汇总通知。 */
    fun enqueue(context: Context, model: LocalCatalogModel): Long {
        modelsDir(context)
        val manager = context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        val request = DownloadManager.Request(Uri.parse(model.urls.first()))
            .setTitle(model.title)
            .setDescription("微玄 · 端侧模型下载（可后台继续）")
            // 只在**下载完成**时让系统弹通知：下载中由市场页进度条 / 退到后台后由
            // ModelDownloadService 统一显示，避免两条通知打架。
            // 注意不能用 VISIBILITY_HIDDEN（值 2）——Android 14+ 起 DownloadManager 会
            // 直接抛 "SecurityException: Invalid value for visibility: 2"，点了下载就闪退。
            .setNotificationVisibility(
                DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_ONLY_COMPLETION,
            )
            .setDestinationInExternalFilesDir(context, null, "$MODEL_DIR/${model.fileName}")
            .setAllowedOverMetered(true)
            .setAllowedOverRoaming(false)
        val id = manager.enqueue(request)
        LocalSettings.recordDownload(model.id, id)
        // 多模态伴生文件（视觉塔）：用派生 key 单独记一个下载任务，与主模型同时开始。
        // 注意伴生文件名**不能改名** —— 运行时靠 stem() 前缀匹配把两者配对（见 data class 注释）。
        model.companionFileName?.let { companion ->
            val companionUrl = model.companionUrls.firstOrNull()
            if (companionUrl != null) {
                runCatching {
                    val req = DownloadManager.Request(Uri.parse(companionUrl))
                        .setTitle("${model.title} · 视觉塔")
                        .setDescription("微玄 · 多模态视觉塔（可后台继续）")
                        .setNotificationVisibility(
                            DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_ONLY_COMPLETION,
                        )
                        .setDestinationInExternalFilesDir(context, null, "$MODEL_DIR/$companion")
                        .setAllowedOverMetered(true)
                        .setAllowedOverRoaming(false)
                    LocalSettings.recordDownload(companionKey(model), manager.enqueue(req))
                }.onFailure { Log.w(TAG, "视觉塔入队失败：${it.message}") }
            }
        }
        // 2026-12-03：不再入队即弹通知。App 内由页面进度条展示，退到后台时
        // EtaApp 的 ProcessLifecycleOwner 回调会调 ModelDownloadService.showInBackground。
        ModelDownloadService.noteEnqueued()
        return id
    }

    fun status(context: Context, model: LocalCatalogModel): ModelDownloadStatus {
        val id = LocalSettings.downloadId(model.id) ?: return ModelDownloadStatus(DownloadState.NONE, 0, 0)
        val manager = context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        manager.query(DownloadManager.Query().setFilterById(id)).use { cursor ->
            if (cursor == null || !cursor.moveToFirst()) {
                LocalSettings.clearDownload(model.id)
                return ModelDownloadStatus(DownloadState.NONE, 0, 0)
            }
            val state = when (
                cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
            ) {
                DownloadManager.STATUS_PENDING -> DownloadState.PENDING
                DownloadManager.STATUS_RUNNING -> DownloadState.RUNNING
                DownloadManager.STATUS_PAUSED -> DownloadState.PAUSED
                DownloadManager.STATUS_SUCCESSFUL -> DownloadState.SUCCEEDED
                else -> DownloadState.FAILED
            }
            val downloaded = cursor.getLong(
                cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR),
            )
            val total = cursor.getLong(
                cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES),
            )
            val reason = cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON))
            return ModelDownloadStatus(
                state = state,
                downloadedBytes = downloaded.coerceAtLeast(0),
                totalBytes = if (total > 0) total else model.sizeBytes,
                reason = reason,
            )
        }
    }

    fun cancel(context: Context, model: LocalCatalogModel) {
        val id = LocalSettings.downloadId(model.id) ?: return
        val manager = context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        runCatching { manager.remove(id) }
        LocalSettings.clearDownload(model.id)
        runCatching { localFile(context, model).delete() }
    }

    fun forget(model: LocalCatalogModel) = LocalSettings.clearDownload(model.id)

    /**
     * 删除已下载文件（连同下载记录）。
     *
     * **同时清理配对的视觉塔**（2026-10-04 修正）：多模态模型是两个文件，
     * 只删主模型会留下 mmproj 孤儿文件（Qwen3-VL 那对是 432MB），用户既看不到也删不掉。
     * 配对规则与运行时 `LlamaServerProcess` 一致 —— 把两侧文件名的量化后缀去掉后互相前缀匹配。
     */
    fun delete(context: Context, file: File): Boolean {
        MODELS.firstOrNull { it.fileName == file.name }?.let { model ->
            forget(model)
            model.companionFileName?.let { companion ->
                LocalSettings.clearDownload(companionKey(model))
                listOf(File(LocalSettings.internalModelsDir(context), companion), File(modelsDir(context), companion))
                    .filter { it.isFile }
                    .forEach { runCatching { it.delete() } }
            }
        }
        // 兜底：即便是用户手动导入、不在市场目录里的 VL 模型，也把同源的视觉塔一并清掉，
        // 避免"删了模型但空间没释放"。
        pairedMmprojFiles(context, file).forEach { runCatching { it.delete() } }
        return runCatching { file.delete() }.getOrDefault(false)
    }

    /**
     * 找出与 [mainFile] 配对的视觉塔文件（可能不存在）。
     *
     * 与运行时的配对规则保持**同一套语义**：去掉量化后缀（`-Q4_K_M` / `-Q8_0` / `-F16` …）后
     * 两侧互相前缀匹配即视为一对。例：
     * `Qwen3VL-4B-Instruct-Q4_K_M.gguf` ↔ `mmproj-Qwen3VL-4B-Instruct-Q8_0.gguf`
     */
    private fun pairedMmprojFiles(context: Context, mainFile: File): List<File> {
        val main = stripQuantSuffix(mainFile.nameWithoutExtension)
        if (main.isEmpty()) return emptyList()
        return listOf(LocalSettings.internalModelsDir(context), modelsDir(context))
            .flatMap { dir -> dir.listFiles().orEmpty().toList() }
            .filter { it.isFile && it.name.startsWith("mmproj-", ignoreCase = true) }
            .filter { candidate ->
                val tower = stripQuantSuffix(candidate.nameWithoutExtension.removePrefix("mmproj-"))
                tower.isNotEmpty() && (tower == main || main.startsWith(tower) || tower.startsWith(main))
            }
    }

    /** 去掉 GGUF 的量化后缀，用于视觉塔与主模型配对。 */
    private fun stripQuantSuffix(name: String): String =
        name.replace(Regex("-(Q\\d[^.]*|IQ\\d[^.]*|F16|F32|BF16)$"), "")
}
