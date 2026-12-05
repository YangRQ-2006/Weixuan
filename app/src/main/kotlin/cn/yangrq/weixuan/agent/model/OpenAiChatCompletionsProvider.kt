package cn.yangrq.weixuan.agent.model

import cn.yangrq.weixuan.agent.runtime.AgentRunController
import cn.yangrq.weixuan.agent.runtime.AgentTokenUsage
import cn.yangrq.weixuan.data.model.OpenAiEndpointMode
import cn.yangrq.weixuan.local.LocalSettings
import cn.yangrq.weixuan.data.model.ProviderSourceTypes
import cn.yangrq.weixuan.config.Prefs
import cn.yangrq.weixuan.data.provider.ProviderSourceRegistry
import cn.yangrq.weixuan.local.GenieXLocalEngine
import cn.yangrq.weixuan.local.LlamaServerProcess
import cn.yangrq.weixuan.local.LocalEngineStatus
import cn.yangrq.weixuan.local.LocalMemoryModel
import android.util.Log
import java.util.UUID
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

private const val TAG = "OpenAiTools"

/**
 * 单轮输出 token 上限（2026-10-11，压运行时功耗）。
 *
 * decode 每 token 都要过完整权重 + KV，是持续满载的主要来源；
 * 正常回答 200~800 token 不受影响，上限只在失控长生成时介入
 * （此前不设 max_tokens，由服务端默认值决定，失控时可占满整个 ctx）。
 */
private const val MAX_OUTPUT_TOKENS = 2048

/**
 * 本地 Agent 单步（带工具）的输出上限（2026-12-02）。
 *
 * GUI 的一步只需要一个工具调用 JSON，实测 30~80 token；给 320 是"失控保护"，
 * 不是让模型写长文。云端/纯聊天不受影响。单步输出从 100~300 token 压到
 * 30~80 token，decode 时间能直接省掉一半以上（decode 是每 token 一次全量 KV 读）。
 */
private const val LOCAL_TOOL_OUTPUT_TOKENS = 384

/** 本地工具描述截断预算（2026-12-02 复核后放宽：100/60 会切掉用法说明的关键从句）。 */
private const val FUNCTION_DESC_MAX = 200
private const val PARAM_DESC_MAX = 120

/**
 * 这些工具的 description 就是操作手册本体，截断会直接改变调用方式，保留全文。
 * 判定用工具名，不做前缀匹配（`skill*` 单独在 [compactLocalToolSchemas] 里放行）。
 */
private val FULL_DESCRIPTION_TOOLS = setOf(
    AgentToolDiscovery.TOOL_NAME,
    "terminal",
    "run_command",
    "observe_screen",
    "read_image",
    "browser_use",
    "memory_write",
    "memory_get",
)

/**
 * 历史 token 硬上限（2026-12-02）。
 *
 * 之前历史配额 = 可用额度 × 50%：ctx 8192 时会涨到 3328，工具再拿 3328，
 * 真实上下文很容易回到 6K+，decode 从 14.5 掉到 4~5 tok/s —— 窗口扩了，速度却没了。
 * 这里把历史压在 1800 以内，配合工具按需加载（~1.5K）把每步输入稳定在 3K 左右。
 * 注意：这是**硬上限**，不随 ctx 放大；12K 长任务模式也保持同一预算，只在需要时
 * 由上层显式提高（后续 P1 的压缩/分层记忆再动）。
 */
private const val LOCAL_HISTORY_TOKEN_CAP = 1800

/**
 * 本地工具 schema 的 token 预算（2026-10-04 按实测重定）。
 *
 * **实测数据**（脚本见 `scripts/bench/agent_eval.py`，服务端 `usage.prompt_tokens`）：
 * - 57 个工具的 schema + system + 一句用户话 = **6110 token**，即 ≈**107 token/工具**
 * - 全部 59 个工具 ≈ **6324 token**，而 `ctx = 6144` → **schema 本身就装不下**
 * - 把描述全删光也只能降到 ≈4225，留不出对话空间 → "精简描述"这条路**算术上就不成立**
 *
 * **预算推导**（`ctx 6144 = 工具 + 系统提示 + 对话历史 + 输出预留`）：
 * ```
 * 6144 − 系统提示(~300) − 输出预留(~800) − 对话历史(留 2000)  →  工具 ≤ ~3000
 * ```
 * 所以取 3400：既能让精选集通过，又给对话留出 ~2400 的活口。
 *
 * ⚠️ 这个常量是**跟着 ctx 走的**：若 `DEFAULT_CTX_CAP` 改了，必须重新推导。
 */
private const val LOCAL_TOOLS_TOKEN_BUDGET = 3400

/**
 * 工具预算的**量化档位**（2026-10-04 修复「带工具每轮都重算整个前缀」）。
 *
 * **问题**：工具集由 [toolTokenBudget] 决定，而该预算原本是**连续值**（随对话长度逐轮漂移）
 * → 每轮下发给 llama-server 的 `tools` JSON 都可能不同。Qwen3 模板把 tools 渲染在
 * `messages[0]` 之后（`system 文本 → "# Tools" → 工具 JSON`），**工具块一变，llama-server 的
 * prompt 前缀缓存从该处起全部失效** → 整个 ~4.8k token 前缀重算（实测 HTP prefill 184 t/s ⇒ 单次约 26s）。
 *
 * **改法**：向下取到最近的档位。同档内多轮预算相同 ⇒ 工具集字节稳定 ⇒ 前缀缓存可命中；
 * 只有跨档时才付一次重算。档位上限仍为 [LOCAL_TOOLS_TOKEN_BUDGET]、下限仍为 [LOCAL_TOOLS_MIN_BUDGET]，
 * 因此**上下文安全性不变**（连续裁剪那版是修「运行失败」的，不能被回退）。
 */
private val LOCAL_TOOLS_BUDGET_TIERS = intArrayOf(3400, 3000, 2600, 2200, 1800, 1400, 1000, 600)

/**
 * 对话历史在「历史 + 工具」可用额度里的占比（另一半给工具）。
 *
 * 额度推导（**全部跟着真实 ctx 走**，见 [localCtx]）：
 * ```
 * 可用 = ctx − 输出预留(1024) − 安全余量(512)
 *  ctx 6144 → 可用 4608 → 历史 2304 / 工具 2304
 *  ctx 8192 → 可用 6656 → 历史 3328 / 工具 3328（工具再受 LOCAL_TOOLS_TOKEN_BUDGET 上限约束）
 * ```
 * 实测印证：`in=6122 / ctx=6144` 时系统提示 + 12 条历史占了 ≈3260 token，
 * 超出 2304 的配额 ⇒ 会被新的 token 预算裁掉，这正是「运行失败」的修复点。
 */
private const val LOCAL_HISTORY_SHARE_PERCENT = 50

/** 单步输出预留（Agent 单步通常 200~800 tokens，留 1024 覆盖带工具参数的长回复）。 */
private const val LOCAL_OUTPUT_RESERVE_TOKENS = 1024

/** 对话历史与工具估算的误差余量（估算取 chars/3 偏大，这里再留一层，防真实 token 超估）。 */
private const val LOCAL_PROMPT_SAFETY_TOKENS = 512

/** 工具预算下限：低于这个数就不值得再砍了（再少还不如直接用核心白名单）。 */
private const val LOCAL_TOOLS_MIN_BUDGET = 600

/** 本地引擎处于 LOADING 时，模型请求最多等它就绪多久（实测加载 ~13 秒，留足余量）。 */
private const val LOCAL_READY_WAIT_MS = 120_000L

/**
 * 本地引擎就绪等待 —— 2026-10-04 修复「一发消息就提示模型请求重试」。
 *
 * **实测证据**（logcat，同一段 21 秒）：
 * ```
 * 12:09:08.778  libllama-server.so: fastrpc/dspqueue 初始化（HTP session 打开中）
 * 12:09:14.413  重试 round=1  code=HTTP_503
 * 12:09:16.461  重试 round=2  code=HTTP_503
 * 12:09:20.525  重试 round=3  code=HTTP_503
 * 12:09:21.772  LlamaServer: llama-server 就绪：http://127.0.0.1:18787/v1
 * ```
 * **503 是 llama-server 子进程自己在加载期间返回的**（不是 App 的包装服务）。
 * 而 Agent 的 run 路径上没有任何"等引擎就绪"的逻辑，只靠退避重试（2s/4s/8s）硬熬 ——
 * 用户看到的就是「模型请求重试」。
 *
 * 注意 18787 的归属（这是上一次修复改错位置的原因）：
 * `LocalSettings.DEFAULT_PORT = 18787`、`BuiltinProviders` 的 baseUrl 指向 `127.0.0.1:18787/v1`，
 * 而自建 runtime 的**子进程 llama-server 也监听 18787** → **Agent 是直连子进程的**，
 * `LocalOpenAiServer`（App 自己的包装服务）并不在这条链路上。
 *
 * 这里只对**回环地址**生效，且只在引擎确实处于 LOADING 时等待：
 * 网络 provider（云端）完全不受影响；"没在加载"的情况仍按原样返回 503，语义不变。
 */
private fun awaitLocalEngineReadyIfLoopback(baseUrl: String) {
    if (!ProviderUrls.isLoopbackUrl(baseUrl)) return
    val engine = GenieXLocalEngine
    if (engine.isReady) return
    if (engine.state.value.status != LocalEngineStatus.LOADING) return
    Log.i(TAG, "本地引擎加载中，模型请求等待就绪（最多 ${LOCAL_READY_WAIT_MS / 1000}s）…")
    val settled = runBlocking {
        withTimeoutOrNull(LOCAL_READY_WAIT_MS) {
            engine.state.first {
                it.status == LocalEngineStatus.READY || it.status == LocalEngineStatus.ERROR
            }
        }
    }
    Log.i(TAG, "本地引擎等待结束：${settled?.status ?: "超时"}")
}

internal object OpenAiChatCompletionsProvider : AgentProviderClient {
    private const val MAX_ERROR_CHARS = 600
    private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

    override val id: String = "openai_chat_completions"

    override val capabilities: ProviderCapabilities =
        ProviderCapabilities(
            endpoint = EndpointKind.CHAT_COMPLETIONS,
            streamingText = true,
            streamingToolCalls = true,
            imageInput = true,
            toolResultImages = false,
            strictTools = false,
            parallelToolCalls = false
        )

    override fun complete(
        request: ProviderRequest,
        runController: AgentRunController,
        onEvent: (ProviderEvent) -> Unit
    ): ProviderResponse {
        val config = request.effectiveConfig
        require(config.openAiEndpointMode == OpenAiEndpointMode.CHAT_COMPLETIONS) {
            "当前 Provider 未配置为 Chat Completions API"
        }
        val url = ProviderUrls.openAiChatCompletionsUrl(config.baseUrl)
        val headers = okhttp3.Headers.Builder()
            .add("Content-Type", "application/json; charset=utf-8")
            .add("Accept", "text/event-stream")
            .apply {
                if (config.apiKey.isNotBlank()) {
                    add("Authorization", "Bearer ${config.apiKey}")
                }
            }
            .also { ProviderRequestHeaders.mergeInto(it, config.baseUrl, config.customHeaders, request.sessionId) }
            .build()

        val requestJson = buildRequestJson(config, request.messages, request.effectiveTools).apply {
            if (!request.purpose.allowsTools) {
                // 压缩请求在本地引擎上刻意沿用主会话前缀（工具定义同样进 prompt 前缀），
                // 只把 tool_choice 压成 none；端点不认这个值时会 400，由调用方退回隔离摘要。
                if (request.prefixPreservingCompaction && (optJSONArray("tools")?.length() ?: 0) > 0) {
                    put("tool_choice", "none")
                } else {
                    remove("tools")
                    remove("tool_choice")
                }
            }
        }
        val existingToolCallIds = ChatToolCallHistory.referencedIds(request.messages) +
            requestJson.optJSONArray("messages")?.let(ChatToolCallHistory::referencedIds).orEmpty()
        val requestBody = requestJson.toString().toRequestBody(JSON_MEDIA_TYPE)

        val httpRequest = Request.Builder()
            .url(url)
            .headers(headers)
            .post(requestBody)
            .build()

        // 2026-10-04 修复：本地引擎在加载模型期间会对任何请求回 HTTP 503 —— 发请求前先等它就绪。
        awaitLocalEngineReadyIfLoopback(config.baseUrl)

        val call = AgentHttpClient.modelClient.newCall(httpRequest)
        val binding = runController.register { call.cancel() }

        try {
            runController.throwIfCancelled()
            onEvent(ProviderEvent.RequestStarted)

            call.execute().use { response ->
                val code = response.code
                onEvent(ProviderEvent.ResponseHeaders(code))
                runController.throwIfCancelled()

                if (!response.isSuccessful) {
                    val errorBody = response.peekBody(16_384).string()
                    throw AgentModelFailure.http(code, errorBody)
                }

                val assistantMessage = readStreamingAssistantMessage(
                    response.body.byteStream(), runController, existingToolCallIds, onEvent,
                )
                onEvent(ProviderEvent.Completed(assistantMessage.optString("finish_reason").ifBlank { null }))
                return ProviderResponse(assistantMessage)
            }
        } catch (throwable: Throwable) {
            runCatching { runController.throwIfCancelled() }
                .getOrElse { interruption -> throw interruption }
            throw throwable
        } finally {
            binding.close()
        }
    }

    /**
     * 工具 schema 压缩（2026-09-26）：本地模型上下文窗口有限（8192），31 个工具的完整
     * schema（含参数级 description）约 7900 tokens → prefill 极慢。压缩策略：截短工具描述
     * （保留核心语义），移除参数级 description（保留参数名与类型，模型可从名字推断）。
     * 压缩后 ~2500 tokens，工具能力完整保留。
     */
    /**
     * 本地模型思考开关 —— **文本软开关路径，只对 Qwen3 系有效**。
     *
     * Qwen3 系用其原生 `/no_think` 文本软开关：追加到**最后一条 user 消息**末尾
     * （放 system 里不生效）。注意 Qwen3 的 chat template 里**并没有** `/no_think` 这个标记
     * —— 它能生效靠的是**模型本身被训练过**识别这段文本，属模型级开关。
     *
     * ⚠️ 该文本对**其它模型族无效**：例如 Spark-X2.5 的模板不解析它、只当普通文本，
     * 那类模型的思考由模板变量 `enable_thinking` 决定 → 见 [applyLocalThinkingTemplateKwargs]。
     *
     * 关闭思考后本地推理显著加速（思考 token 常占生成量的大头）。云端模型走标准 reasoning_effort。
     */
    private fun applyLocalThinkingSwitch(
        messages: JSONArray,
        config: AgentModelClient.ModelConfig,
        hasTools: Boolean = false,
    ): JSONArray {
        val isLocal = config.baseUrl.contains("127.0.0.1") || config.baseUrl.contains("localhost")
        // Agent 单步（带工具）默认关思考：一步只需要一个动作，思考 token 往往比动作本身还长。
        // 纯聊天仍尊重用户的全局开关。
        val disable = !localThinkingAllowed() || (hasTools && isLocal)
        if (!disable) return messages
        if (!isLocal) return messages
        if (messages.length() == 0) return messages
        // Qwen3 官方软开关须落在"最后一条 user 消息"末尾（放 system 中不生效）。
        // 只替换最后一条 user 的副本，不原地改调用方持有的历史数组 —— AgentLoop 会跨轮复用
        // 同一份 messages，原地追加会让 `/no_think` 每轮重复累积。
        for (i in messages.length() - 1 downTo 0) {
            val m = messages.optJSONObject(i) ?: continue
            if (m.optString("role") == "user") {
                val content = m.optString("content")
                if (!content.contains("/no_think")) {
                    val copy = JSONObject(m.toString())
                        .put("content", content + " /no_think")
                    val out = JSONArray()
                    for (j in 0 until messages.length()) out.put(messages.get(j))
                    out.put(i, copy)
                    return out
                }
                return messages
            }
        }
        return messages
    }

    /**
     * 本地模型思考开关 —— **聊天模板变量路径**（Spark-X2.5 等模型族）。
     *
     * 背景：Spark-X2.5 的 chat template 开头就是
     * `{%- set enable_thinking = enable_thinking | default(true) %}` ——
     * 思考由模板变量控制，**且模板默认值就是 true**。它既不认 Qwen3 的 `/no_think` 文本，
     * 也拿不到 reasoning_effort，所以「思考开关」在它身上完全失效、永远在思考。
     *
     * 修法：把开关值经 `chat_template_kwargs` 显式下发。已核对我们自建 runtime 的
     * server-common.cpp：该字段会被并入模板的 extra_context，并被**特别解析**
     * （enable_thinking → inputs.enable_thinking）。
     *
     * ⚠️ 必须传**布尔**量：server-common.cpp 对字符串类型的 enable_thinking 会直接抛
     * invalid_argument（"expected boolean, got string"）。
     *
     * 为什么不改用标准 `reasoning_effort`：我们这版 server 确实支持它（`"none"` 同样会映射为
     * enable_thinking=false），但 Qwen3VL 与 Spark-X2.5 的模板里 `reasoning_effort` 出现 0 次，
     * 传了也是空转，故本地统一用布尔量表达开/关。
     *
     * 对不使用该变量的模板多传一个变量是安全的：llama.cpp 自己就会**无条件**向所有模板注入
     * extra_context（common_chat_extra_context 里的 datetime / date_string），可见未使用的
     * 变量不会导致模板求值失败。
     *
     * 仅在本地回环地址下发：云端 OpenAI 兼容端点不认识该字段，可能直接 400。
     */
    private fun applyLocalThinkingTemplateKwargs(
        request: JSONObject,
        config: AgentModelClient.ModelConfig,
        hasTools: Boolean = false,
    ) {
        val url = config.baseUrl
        if (!url.contains("127.0.0.1") && !url.contains("localhost")) return
        // 带工具的 Agent 单步强制关思考（与 applyLocalThinkingSwitch 保持一致）；
        // 纯聊天仍按用户全局开关。
        val thinking = if (hasTools) false else localThinkingAllowed()
        request.put(
            "chat_template_kwargs",
            JSONObject().put("enable_thinking", thinking),
        )
        // 兜底（2026-12-02）：同一版本的 server 也支持 reasoning_effort，`none` 会被映射成
        // enable_thinking=false。有些模板只读 reasoning_effort、不读模板变量，两条一起发能覆盖
        // 两种情况；思考开启时不发（避免覆盖用户/厂商的高 effort 设置）。
        if (!thinking) request.put("reasoning_effort", "none")
        // 纯 JVM 单测里 android.util.Log 未 mock，日志失败不应影响请求构造。
        runCatching { Log.i(TAG, "本地思考开关：enable_thinking=$thinking（hasTools=$hasTools）") }
    }

    /**
     * 本地思考的**最终生效值**：本地页开关与全局「深度思考」开关取交集。
     *
     * 2026-12-02 修复：此前本地路径只读 [LocalSettings.thinkingEnabled]，用户在设置主页关掉
     * 「深度思考」后对本地模型完全无效（两个开关各写各的 SharedPreferences）。取交集后
     * 任一开关关闭都能真正停掉思考；两处都开才思考。
     */
    private fun localThinkingAllowed(): Boolean =
        runCatching { LocalSettings.thinkingEnabled }.getOrDefault(false) &&
            Prefs.isEnabled(Prefs.Keys.AGENT_THINKING_ENABLED)

    /**
     * 历史裁剪（本地小窗口优化）：只保留最近 maxCount 条消息，并保证 tool 消息与其
     * 前置 assistant（含 tool_calls）配对完整——否则 llama.cpp 会以 400 拒绝请求。
     * 云端大窗口模型不受影响（消息数未超限时原样返回）。
     */
    /**
     * 按 **token 预算**压缩对话历史 —— 2026-10-04 修复「运行失败」。
     *
     * **旧实现的问题**：只按**条数**截断（`maxCount = 12`），完全不看 token 数：
     * ```kotlin
     * if (messages.length() <= maxCount) return messages
     * var start = messages.length() - maxCount
     * ```
     * 12 条消息里只要夹着几条 `observe_screen` 的 UI 树 dump（单条可达上千 token），
     * 就能把上下文吃光。实测代价：
     * ```
     * 13:09:14  prompt eval = 12004ms / 6122 tokens       ← 6122 / ctx 6144
     * 13:09:14  slot release: n_tokens = 6138, truncated = 0
     * 13:09:15  srv send_error: task id = 21  →  run_failed
     * ```
     *
     * **新实现**：从最新往回累加，累计超出 [LOCAL_HISTORY_TOKEN_BUDGET] 就丢弃更旧的消息。
     * 另有一条硬要求：**不能以 `role=tool` 开头** —— 它的 `assistant(tool_calls)` 一旦被截掉，
     * 请求会被判非法（这也是旧实现在此处的处理，保留）。
     *
     * 与工具预算的分工：历史先压到 ≤ [LOCAL_HISTORY_TOKEN_BUDGET]，
     * 工具再拿 `ctx − 历史估算 − 输出预留 − 安全余量`（见 [toolTokenBudget]）。
     * 两者之和恒 ≤ ctx，不会再出现"历史一长就爆"。
     */
    private fun trimHistory(
        messages: JSONArray,
        config: AgentModelClient.ModelConfig,
    ): JSONArray {
        if (messages.length() == 0) return messages
        // 只看本地循环地址：云端模型窗口通常 128K，套用本地 1800 token 的历史上限
        // 会把多轮上下文和工具轨迹砍掉，属于对云端能力的误伤。
        if (!ProviderUrls.isLoopbackUrl(config.baseUrl)) return messages
        val budget = localHistoryBudget()
        val estimated = estimateHistoryTokens(messages)
        // 关键：只在**真的超预算**时才裁，且一次裁到 60%，形成"台阶式"压缩。
        // 旧实现每轮都贴着预算裁，前缀每步都变 → llama-server 前缀缓存全废、每步重付全量 prefill。
        if (estimated <= budget) return messages
        val target = (budget * 3 / 5).coerceAtLeast(600)
        var total = 0
        var start = messages.length()
        var i = messages.length() - 1
        while (i >= 0) {
            val cost = estimateHistoryTokens(JSONArray().put(messages.optJSONObject(i))) + 4
            if (total + cost > target) break
            total += cost
            start = i
            i--
        }
        // 不能以 tool 结果开头（其配对的 assistant(tool_calls) 已被截掉 → 请求非法）
        while (start < messages.length() && messages.optJSONObject(start)?.optString("role") == "tool") {
            start++
        }
        // 极端情况：单条就超预算 → 至少保留最后一条，总比空消息列表好
        if (start >= messages.length()) start = messages.length() - 1
        if (start == 0) return messages
        val out = JSONArray()
        for (k in start until messages.length()) {
            messages.optJSONObject(k)?.let { out.put(it) }
        }
        Log.i(
            TAG,
            "历史超预算：${messages.length()} 条 → ${out.length()} 条（估算 $estimated token，" +
                "预算 $budget，压到 $target）",
        )
        return out
    }

    /**
     * 超预算时优先保留的工具（**按用途精选的 28 个**，不再是原来那 12 个）。
     *
     * 为什么换掉原来那份：原白名单只有 12 个基础操作工具，把
     * `read_file / write_file / list_directory / set_clipboard / get_clipboard /
     * open_system_panel / skills_list / memory_get / read_image / recent_notifications /
     * get_setting / set_alarm / set_timer` 全部砍掉了 —— 实测（26 条真实中文语句）显示
     * 模型在这些场景只能拿近似工具硬顶（`read_file→run_command`、`open_system_panel→press_key`、
     * `browser_use→launch_app`），**工具选择准确率从 84.6% 掉到 50%**。
     *
     * 选取原则：覆盖「观察 → 操作 → 验证」主循环 + 文件/剪贴板 + 最常用的设备控制 + 记忆/技能，
     * 并刻意排除冗余项（如 `terminal` 与 `run_command` 重复、`open_uri` 已被 `launch_app` 覆盖）。
     *
     * ⚠️ **这份名单尚未经过实测校准** —— 按实测 ≈107 token/工具，28 个 ≈3000 token，落在 3400 预算内。
     * 但"选了这 28 个之后准确率是多少"必须用 `agent_eval.py` 重新测，不能凭感觉认为它更好。
     */
    private val preferredToolNames = linkedSetOf(
        // 工具发现入口必须常驻：预算极紧时它是唯一的“救命通道”，不能被裁掉。
        AgentToolDiscovery.TOOL_NAME,
        // 观察 / 上下文
        "get_current_context", "observe_screen", "read_image", "recent_notifications",
        // 应用
        "launch_app", "search_apps",
        // 手势
        "tap", "tap_element", "long_press_element", "swipe", "scroll",
        // 文本输入
        "type_text", "press_key", "set_clipboard", "get_clipboard",
        // 等待与校验
        "wait", "wait_for_text",
        // 文件
        "read_file", "write_file", "list_directory",
        // 命令
        "run_command", "terminal",
        // 系统面板与设置
        "open_system_panel", "get_setting",
        // 设备
        "set_alarm", "set_timer",
        // 记忆与技能
        "memory_get", "memory_write", "skills_list",
    )

    /** 核心兜底白名单（比精选集更小，仅当精选集仍超预算时才启用）。 */
    private val coreToolNames = setOf(
        "get_current_context", "launch_app", "search_apps",
        "tap", "tap_element", "type_text", "press_key", "swipe",
        "observe_screen", "wait", "wait_for_text", "run_command",
    )

    /**
     * 工具裁剪 —— 2026-10-04 按实测重做（三层降级）。
     *
     * **旧逻辑是负优化**：原来只要 `tools.length() > 40` 就砍成 12 个核心工具，实测：
     *   · 39 工具 → 选对 **22/26 = 84.6%**（prompt 4786 token，装得下）
     *   · 白名单 12 工具 → 选对 **13/26 = 50%**
     * 因为被砍掉的正是模型会用对的工具。
     *
     * **新逻辑**：全量装得下就一个都不砍；装不下才退到 28 个精选工具；
     * 精选仍超预算（ctx 更小或工具更多时）再退到 12 个核心白名单兜底。
     * 每层都打日志，便于线上核对"模型到底看得到多少工具"。
     */
    private fun compactTools(
        tools: JSONArray,
        messages: JSONArray,
        config: AgentModelClient.ModelConfig,
    ): JSONArray {
        // 本地小模型：工具 schema 是首轮 prompt 的最大固定开销（实测 12 个约 2.8k token）。
        // 只压缩 description，不动 name/type/required/enum —— 参数语义保留，选工具仍靠名字与短描述。
        val effectiveTools = if (ProviderUrls.isLoopbackUrl(config.baseUrl)) {
            compactLocalToolSchemas(tools)
        } else {
            tools
        }
        if (effectiveTools.length() == 0) return effectiveTools
        // 实测标定：57 工具 ≈ 6110 token、JSON 文本 ≈25200 字符 → 约 4.1 字符/token（以实测为准）。
        // 这里取 3（估偏大）保守处理：宁可少给，也不要估小了把上下文撑爆。
        val est = effectiveTools.toString().length / 3
        val budget = toolTokenBudget(messages, config)
        if (est <= budget) {
            // 纯 JVM 单测里 android.util.Log 未 mock，日志失败不应影响请求构造。
            runCatching { Log.i(TAG, "工具集完整下发：${effectiveTools.length()} 个，估算 $est token（本次预算 $budget）") }
            return effectiveTools
        }

        // ① 先按优先级取精选工具。
        //    注意：**不是所有名字都一定存在** —— `AgentToolCapabilities.project()` 会按权限过滤
        //    （通知读取 / 短信 / 健康数据等需要特殊授权的会被摘掉）。
        //    实测某次 59 个运行时工具里，我的 28 个精选只命中 18 个。
        val out = JSONArray()
        val byName = HashMap<String, JSONObject>()
        for (i in 0 until effectiveTools.length()) {
            val t = effectiveTools.optJSONObject(i) ?: continue
            val n = t.optJSONObject("function")?.optString("name").orEmpty()
            byName[n] = t
        }
        for (name in preferredToolNames) byName[name]?.let { out.put(it) }

        // ② 预算还有余量就把其余可用工具按原顺序补进来。
        //    旧写法只用精选名单，命中 18 个后还剩 ~850 token 预算白白闲置，
        //    而运行时另有 ~41 个可用工具（唤醒/通知/媒体控制等）完全没机会出现。
        val selected = HashSet<String>()
        for (i in 0 until out.length()) {
            selected.add(out.optJSONObject(i)?.optJSONObject("function")?.optString("name").orEmpty())
        }
        var chars = out.toString().length
        for (i in 0 until effectiveTools.length()) {
            val t = effectiveTools.optJSONObject(i) ?: continue
            val n = t.optJSONObject("function")?.optString("name").orEmpty()
            if (n in selected) continue
            val cost = t.toString().length + 1
            if ((chars + cost) / 3 > budget) break
            out.put(t)
            chars += cost
        }

        val estOut = out.toString().length / 3
        if (out.length() == 0) {
            Log.w(TAG, "精选名单全部不存在于当前可用工具集，回退为全量（可能超预算，请检查 capabilities）")
            return effectiveTools
        }
        val sb = StringBuilder()
        for (i in 0 until out.length()) {
            if (i > 0) sb.append(',')
            sb.append(out.optJSONObject(i)?.optJSONObject("function")?.optString("name"))
        }
        Log.w(
            TAG,
            "工具集 ${effectiveTools.length()} 个估算 $est token 超本次预算 $budget，" +
                "按优先级填充为 ${out.length()} 个（估算 $estOut token）：$sb",
        )
        return out
    }

    /**
     * 本地模型的工具 schema 瘦身：只截 description，保留 name / type / required / enum / default。
     *
     * 2026-12-02 复核修正：最初一刀切到 100/60 字符，结构虽然完整，但**用法说明被截断**——
     * `terminal`（872 字符）只剩首句，丢掉了 environment/action/async/daemon 语义；
     * `observe_screen`（294 字符）丢掉了"何时补截图"；`find_tools` 恰好把触发条件
     * "当前工具列表里找不到时才调用"切掉，等于把发现通道的说明书撕了。
     * 4B 选工具靠的不只是名字，**怎么调、什么时候调**同样在描述里，因此改为：
     *  - 句子边界截断（不切半句、不留断头规则）；
     *  - 关键工具保留完整描述（发现入口 / 终端 / 读屏 / 记忆 / Skill）；
     *  - 参数描述放宽到 120 字符（`coordinate_space` 这类默认值语义不能被切掉）。
     */
    private fun compactLocalToolSchemas(tools: JSONArray): JSONArray {
        val out = JSONArray()
        for (i in 0 until tools.length()) {
            val tool = tools.optJSONObject(i) ?: continue
            val copy = JSONObject(tool.toString())
            copy.optJSONObject("function")?.let { fn ->
                val name = fn.optString("name").orEmpty()
                val fullDescription = name in FULL_DESCRIPTION_TOOLS || name.startsWith("skill")
                trimDescription(fn, if (fullDescription) Int.MAX_VALUE else FUNCTION_DESC_MAX)
                fn.optJSONObject("parameters")?.let { params ->
                    trimDescription(params, PARAM_DESC_MAX)
                    params.optJSONObject("properties")?.let { props ->
                        val keys = props.keys()
                        while (keys.hasNext()) {
                            val key = keys.next()
                            props.optJSONObject(key)?.let { trimDescription(it, PARAM_DESC_MAX) }
                        }
                    }
                }
            }
            out.put(copy)
        }
        return out
    }

    /**
     * 截断描述，但**只在句子边界处**落刀：宁可少省几个字，也不要留下"若观察已过期，先"
     * 这种半句指令——小模型会把断句当成完整规则执行。
     */
    private fun trimDescription(node: JSONObject, max: Int) {
        val description = node.optString("description")
        if (description.length > max) {
            node.put("description", truncateAtSentence(description, max))
        }
        node.optJSONObject("items")?.let { trimDescription(it, max) }
        node.optJSONArray("anyOf")?.let { array ->
            for (i in 0 until array.length()) {
                array.optJSONObject(i)?.let { trimDescription(it, max) }
            }
        }
    }

    private fun truncateAtSentence(text: String, max: Int): String {
        if (text.length <= max) return text
        val head = text.take(max)
        val boundary = head.indexOfLast { it == '。' || it == '！' || it == '？' || it == '\n' || it == ';' }
        // 边界太靠前（<60% 预算）说明这一句本身超长，退回硬截并加省略号，避免描述退化成一句碎片。
        return if (boundary >= max * 0.6) head.take(boundary + 1) else head.trimEnd() + "…"
    }

    /**
     * 本次请求的工具 token 预算 —— **必须扣掉真实的消息体积**（2026-10-04 修复「运行失败」）。
     *
     * **踩过的坑**：上一版用固定常量 3400，完全没考虑对话历史。实测代价：
     * ```
     * 13:09:14  slot print_timing: prompt eval = 12004ms / 6122 tokens
     * 13:09:14  slot release: n_tokens = 6138, truncated = 0     ← ctx 6144 已满
     * 13:09:15  srv send_error: task id = 21                     → 13:09:15.868 run_failed
     * ```
     * `in=6122` 里系统提示 + 对话历史就占了 ≈3260 token（我原以为只有 ~300，差了一个数量级），
     * 27 个工具（≈2860）一加就爆。历史越长越严重 —— **任何固定预算都必然会被历史挤爆**。
     *
     * 所以改为动态：`预算 = ctx − 消息估算 − 输出预留 − 安全余量`。
     * 历史短时自然给得多（上限仍是 [LOCAL_TOOLS_TOKEN_BUDGET]），历史长时自动收缩，
     * 宁可少给工具也不要让请求进不去上下文。
     */
    private fun toolTokenBudget(messages: JSONArray, config: AgentModelClient.ModelConfig): Int {
        // 云端 provider 上下文大得多，沿用原来的固定上限，避免误伤。
        if (!ProviderUrls.isLoopbackUrl(config.baseUrl)) return LOCAL_TOOLS_TOKEN_BUDGET
        val avail = localPromptBudget(localCtx()) - estimateHistoryTokens(messages)
        // 向下取到最近的档位：同档内多轮工具集**字节稳定** → llama-server 前缀缓存可命中
        // （见 LOCAL_TOOLS_BUDGET_TIERS；跨档才付一次重算）。
        // 连最小档都不够（历史异常膨胀）时退回原来的连续裁剪，保证请求一定进得去上下文。
        return LOCAL_TOOLS_BUDGET_TIERS.firstOrNull { it <= avail }
            ?: avail.coerceIn(LOCAL_TOOLS_MIN_BUDGET, LOCAL_TOOLS_TOKEN_BUDGET)
    }

    /**
     * 历史消息 token 估算 —— **图片 base64 不按字节折算**。
     * 视觉塔把整张图压缩成约 500 token（GGUF: image_size=768,
     * patch=16 → 48×48 patch → merger 后约 500）；按字节折算
     * 会把 ~200KB 的 base64 算成 ~6.6 万 token → 预算塌到最低
     * 档（600）→ 但精选工具集【无条件保留】（实测 13 个 ≈ 1803
     * token）照常进请求 → 历史 + 工具 + 图片 > ctx → HTTP 400
     * （「模型请求参数无效」，2026-10-11 读屏幕一轮后复现）。
     * 修正后预算回到真实档位，工具集与实际体积匹配，请求进得去。
     */
    private fun estimateHistoryTokens(messages: JSONArray): Int {
        val raw = messages.toString()
        var chars = raw.length
        var i = raw.indexOf("data:image/")
        while (i >= 0) {
            val end = raw.indexOf('"', i)
            if (end <= i) break
            // 扣除该段 base64 的字节数，改按 500 token（≈1500 字符）计
            chars -= (end - i) - 500 * 3
            i = raw.indexOf("data:image/", end)
        }
        return chars / 3
    }

    /**
     * **实际生效**的上下文窗口。
     * 窗口由内存阶梯 8192/6144/4096 现算（[LocalMemoryModel.plan]），未必等于 `DEFAULT_CTX_CAP`；
     * 预算必须按真实窗口分配，否则阶梯落到 4096 时按 6144 算的预算会撑爆上下文。
     */
    private fun localCtx(): Int =
        LlamaServerProcess.activeContextSize.takeIf { it > 0 } ?: LocalMemoryModel.DEFAULT_CTX_CAP

    /** 「历史 + 工具」共享的可用额度（已扣掉输出预留与安全余量）。 */
    private fun localPromptBudget(ctx: Int): Int =
        (ctx - LOCAL_OUTPUT_RESERVE_TOKENS - LOCAL_PROMPT_SAFETY_TOKENS).coerceAtLeast(1200)

    /** 历史配额 = min(可用额度 × [LOCAL_HISTORY_SHARE_PERCENT], [LOCAL_HISTORY_TOKEN_CAP])。 */
    private fun localHistoryBudget(): Int =
        minOf(
            localPromptBudget(localCtx()) * LOCAL_HISTORY_SHARE_PERCENT / 100,
            LOCAL_HISTORY_TOKEN_CAP,
        ).coerceAtLeast(600)

    private fun buildRequestJson(
        config: AgentModelClient.ModelConfig,
        messages: JSONArray,
        tools: JSONArray
    ): JSONObject {
        val sourceType = ProviderSourceRegistry.resolve(
            providerId = config.providerId,
            sourceType = config.providerSourceType,
            baseUrl = config.baseUrl,
            providerType = config.providerType,
        )
        val hasTools = tools.length() > 0
        val isLocal = ProviderUrls.isLoopbackUrl(config.baseUrl)
        // 本地 Agent 的一步只需要一个工具调用 JSON；给 384 是失控保护。
        // 纯聊天/云端仍用 2048，避免误伤长回答。
        val maxOutput = if (hasTools && isLocal) LOCAL_TOOL_OUTPUT_TOKENS else MAX_OUTPUT_TOKENS
        val finalMessages = OpenAiRequestMessages.forChatCompletions(
            applyLocalThinkingSwitch(trimHistory(messages, config), config, hasTools),
        )
        val finalTools = compactTools(tools, finalMessages, config)
        if (isLocal) {
            runCatching {
                Log.i(
                    TAG,
                    "本地请求估算：messages≈${estimateHistoryTokens(finalMessages)} token，" +
                        "tools=${finalTools.length()} 个/${finalTools.toString().length} 字符",
                )
            }
        }
        return JSONObject()
            .put("model", config.model)
            .put("stream", true)
            // 单轮输出上限：decode 是持续满载，限制失控长生成（见 MAX_OUTPUT_TOKENS）
            .put("max_tokens", maxOutput)
            // 让 llama.cpp 在流式结束时返回 usage（含 completion_tokens），供计算实际速率；
            // OpenRouter 不接受该参数，放到下面的 .also 里按来源条件添加。
            .put("messages", finalMessages)
            .put("tools", finalTools)
            .put("tool_choice", "auto")
            .also { request ->
                if (sourceType != ProviderSourceTypes.OPENROUTER) {
                    request.put("stream_options", JSONObject().put("include_usage", true))
                }
                applyLocalThinkingTemplateKwargs(request, config, hasTools)
                mergeExtraBody(request, config.extraBodyJson)
                RequestBodyMerge.mergeCustomBody(request, config.customBody)
                ProviderReasoning.applyOpenAiCompatibleRequest(request, config)
            }
    }

    private fun readStreamingAssistantMessage(
        stream: java.io.InputStream?,
        runController: AgentRunController,
        existingToolCallIds: Set<String>,
        onEvent: (ProviderEvent) -> Unit
    ): JSONObject {
        if (stream == null) error("模型接口未返回响应流")
        val content = StringBuilder()
        val reasoningContent = StringBuilder()
        val toolCalls = linkedMapOf<Int, StreamingToolCall>()
        var usage: AgentTokenUsage? = null
        // 流式响应不含 llama.cpp 的 timings，改为客户端测速（首 token 延迟 + 解码速率）
        val streamStartMs = System.currentTimeMillis()
        var firstTokenMs = 0L
        var sawStreamData = false
        var sawDone = false
        var finishReason: String? = null
        var nextContentIndex = 0
        var activeVisibleBlock: StreamingVisibleBlock? = null

        fun finishActiveVisibleBlock() {
            val block = activeVisibleBlock ?: return
            onEvent(
                ProviderEvent.BlockEnd(
                    kind = block.kind,
                    index = block.contentIndex,
                    content = block.content.toString(),
                )
            )
            activeVisibleBlock = null
        }

        fun appendVisibleDelta(kind: AssistantBlockKind, delta: String) {
            if (delta.isEmpty()) return
            if (firstTokenMs == 0L) firstTokenMs = System.currentTimeMillis() - streamStartMs
            var block = activeVisibleBlock
            if (block?.kind != kind) {
                finishActiveVisibleBlock()
                block = StreamingVisibleBlock(
                    kind = kind,
                    contentIndex = nextContentIndex++,
                ).also { created ->
                    activeVisibleBlock = created
                    onEvent(ProviderEvent.BlockStart(kind, created.contentIndex))
                }
            }
            block.content.append(delta)
            onEvent(ProviderEvent.BlockDelta(kind, block.contentIndex, delta))
        }

        readProviderSse(stream, runController) { _, data ->
            sawStreamData = true
            val payload = data.trim()
            if (payload == "[DONE]") {
                sawDone = true
                return@readProviderSse false
            }
            val chunk = JSONObject(payload)
            throwStreamingErrorIfPresent(chunk)
            parseUsage(chunk)?.let { parsedUsage ->
                usage = parsedUsage
                onEvent(ProviderEvent.Usage(parsedUsage))
            }
            val choices = chunk.optJSONArray("choices")
            if (choices == null || choices.length() == 0) return@readProviderSse true
            val choice = choices.optJSONObject(0) ?: return@readProviderSse true
            val reason = choice.optString("finish_reason")
            if (reason.isNotBlank() && reason != "null") {
                finishReason = reason
            }
            if (reason == "error") {
                error("模型接口 SSE 以 error 结束")
            }
            val delta = choice.optJSONObject("delta") ?: JSONObject()
            val reasoningDelta = visibleReasoningDelta(delta)
            if (reasoningDelta.isNotEmpty()) {
                reasoningContent.append(reasoningDelta)
                appendVisibleDelta(AssistantBlockKind.THINKING, reasoningDelta)
            }
            if (delta.has("content") && !delta.isNull("content")) {
                val text = delta.optString("content")
                if (text.isNotEmpty()) {
                    content.append(text)
                    appendVisibleDelta(AssistantBlockKind.TEXT, text)
                }
            }
            val deltaToolCalls = delta.optJSONArray("tool_calls") ?: JSONArray()
            if (deltaToolCalls.length() > 0) finishActiveVisibleBlock()
            for (i in 0 until deltaToolCalls.length()) {
                val item = deltaToolCalls.optJSONObject(i) ?: continue
                val index = item.optInt("index", i)
                val call = toolCalls.getOrPut(index) {
                    StreamingToolCall(
                        index = index,
                        contentIndex = nextContentIndex++,
                    ).also { created ->
                        onEvent(
                            ProviderEvent.BlockStart(
                                kind = AssistantBlockKind.TOOL_CALL,
                                index = created.contentIndex,
                            )
                        )
                    }
                }
                if (item.has("id") && !item.isNull("id")) {
                    item.optString("id").takeIf(String::isNotBlank)?.let { call.id = it }
                }
                if (item.has("type") && !item.isNull("type")) call.type = item.optString("type").ifBlank { "function" }
                val function = item.optJSONObject("function")
                val nameDelta = function?.takeIf { it.has("name") && !it.isNull("name") }?.optString("name").orEmpty()
                val argsDelta = function?.takeIf { it.has("arguments") && !it.isNull("arguments") }?.optString("arguments").orEmpty()
                if (nameDelta.isNotEmpty()) call.name.append(nameDelta)
                if (argsDelta.isNotEmpty()) call.arguments.append(argsDelta)
                if (argsDelta.isNotEmpty()) {
                    onEvent(
                        ProviderEvent.BlockDelta(
                            kind = AssistantBlockKind.TOOL_CALL,
                            index = call.contentIndex,
                            delta = argsDelta,
                        )
                    )
                }
            }
            if (finishReason != null) finishActiveVisibleBlock()
            true
        }

        if (!sawStreamData) throw AgentModelFailure.incompleteStream("模型接口未返回 SSE data chunk")
        if (!sawDone && finishReason == null) throw AgentModelFailure.incompleteStream("模型接口 SSE 流未正常结束")

        finishActiveVisibleBlock()
        resolveToolCallIds(toolCalls.values, existingToolCallIds)
        toolCalls.values.sortedBy { it.contentIndex }.forEach { call ->
            onEvent(
                ProviderEvent.BlockEnd(
                    kind = AssistantBlockKind.TOOL_CALL,
                    index = call.contentIndex,
                    blockId = call.id,
                    name = call.name.toString().ifBlank { null },
                    content = call.arguments.toString(),
                )
            )
        }

        // 客户端测速：流式响应无 timings，用 usage 的 completion_tokens 与实耗估算解码速率
        val elapsedTotalMs = (System.currentTimeMillis() - streamStartMs).toDouble()
        val decodeMs = (elapsedTotalMs - firstTokenMs).coerceAtLeast(1.0)
        val outTokens = usage?.outputTokens
        val measuredSpeed = if (outTokens != null && outTokens > 0) outTokens / (decodeMs / 1000.0) else null
        val measuredTtft = firstTokenMs.takeIf { it > 0 }?.toDouble()
        // 客户端测速（流式无 timings 时兜底）：usage 可能整体为 null，若直接 usage?.copy(...)
        // 会把测出来的速度一起丢掉，导致界面永远看不到 tok/s。
        val baseUsage = usage ?: AgentTokenUsage()
        // 思考开关是否生效的现场证据：关闭思考时仍出现 reasoning 段，说明模板变量没被采纳。
        if (reasoningContent.isNotEmpty()) {
            runCatching {
                Log.i(
                    TAG,
                    "响应含思考段 ${reasoningContent.length} 字；本地开关 thinkingEnabled=${LocalSettings.thinkingEnabled}",
                )
            }
        }
        val mergedUsage = baseUsage.copy(
            tokensPerSecond = usage?.tokensPerSecond ?: measuredSpeed,
            ttftMs = usage?.ttftMs ?: measuredTtft,
        ).takeUnless { it.isEmpty }

        return JSONObject()
            .put("role", "assistant")
            .put("content", content.toString())
            .put("reasoning_content", reasoningContent.toString())
            .put("finish_reason", finishReason.orEmpty())
            .also { message ->
                mergedUsage?.let { message.put("usage", it.toJson()) }
            }
            .also { message ->
                if (toolCalls.isNotEmpty()) {
                    message.put(
                        "tool_calls",
                        JSONArray().also { array ->
                            toolCalls.values.sortedBy { it.index }.forEach { call ->
                                array.put(call.toJson())
                            }
                        }
                    )
                }
            }
    }

    /**
     * 统一确定本回合所有工具调用的 ID。
     *
     * 服务端给了 ID 就保留；没给或给了空串的，用**唯一且不与历史冲突**的 ID 补齐，
     * 保证「结束事件 / 落库历史 / 下一回合回传」三处使用同一个 ID。
     * 前缀沿用上游的 `call_eta_`（ID 对服务端不透明，保持与上游行为一致）。
     */
    private fun resolveToolCallIds(calls: Collection<StreamingToolCall>, existingIds: Set<String>) {
        if (calls.isEmpty()) return
        val reservedIds = existingIds.toMutableSet().apply {
            calls.mapNotNullTo(this) { it.id }
        }
        val assignedIds = existingIds.toMutableSet()
        val prefix = "call_eta_${UUID.randomUUID().toString().replace("-", "")}_"
        var nextId = 0
        calls.sortedBy { it.index }.forEach { call ->
            if (call.id?.let(assignedIds::add) != true) {
                var generated: String
                do {
                    generated = "$prefix${nextId++}"
                } while (!reservedIds.add(generated))
                call.id = generated
                assignedIds += generated
            }
        }
    }

    private data class StreamingToolCall(
        val index: Int,
        val contentIndex: Int,
        var id: String? = null,
        var type: String = "function",
        val name: StringBuilder = StringBuilder(),
        val arguments: StringBuilder = StringBuilder()
    ) {
        fun toJson(): JSONObject {
            val functionName = name.toString().trim()
            return JSONObject()
                .put("id", requireNotNull(id))
                .put("type", type.ifBlank { "function" })
                .put(
                    "function",
                    JSONObject()
                        .put("name", functionName)
                        .put("arguments", arguments.toString())
                )
        }
    }

    private data class StreamingVisibleBlock(
        val kind: AssistantBlockKind,
        val contentIndex: Int,
        val content: StringBuilder = StringBuilder(),
    )

    private fun visibleReasoningDelta(delta: JSONObject): String {
        // 同一分片的纯文本与结构化字段可重复携带相同思考，只消费一种表示。
        for (key in listOf("reasoning_content", "reasoning")) {
            (delta.opt(key) as? String)?.takeIf { it.isNotEmpty() }?.let { return it }
        }
        val details = delta.optJSONArray("reasoning_details") ?: return ""
        return buildString {
            for (index in 0 until details.length()) {
                val detail = details.optJSONObject(index) ?: continue
                val key = when (detail.optString("type")) {
                    "reasoning.text" -> "text"
                    "reasoning.summary" -> "summary"
                    else -> continue
                }
                (detail.opt(key) as? String)?.let(::append)
            }
        }
    }

    private fun mergeExtraBody(request: JSONObject, extraBodyJson: String) {
        if (extraBodyJson.isBlank()) return
        val extraBody = JSONObject(extraBodyJson)
        extraBody.keys().forEach { key ->
            request.put(key, extraBody.get(key))
        }
    }

    private fun throwStreamingErrorIfPresent(chunk: JSONObject) {
        val streamError = chunk.optJSONObject("error") ?: return
        val code = streamError.opt("code")
            ?.toString()
            ?.takeIf { it.isNotBlank() && it != "null" }
        val errorType = streamError.optJSONObject("metadata")
            ?.optString("error_type")
            ?.takeIf { it.isNotBlank() && it != "null" }
        val context = listOfNotNull(
            code?.let { "code=$it" },
            errorType?.let { "type=$it" },
        ).joinToString(", ")
        val message = streamError.optString("message")
            .ifBlank { "未提供错误信息" }
            .compactError()
        throw AgentModelFailure.stream(
            streamError,
            "模型接口 SSE 返回错误${context.takeIf { it.isNotBlank() }?.let { " ($it)" }.orEmpty()}：$message",
        )
    }

    private fun parseUsage(chunk: JSONObject): AgentTokenUsage? {
        // 注意：usage 缺失时不能直接返回 null —— 自建 llama.cpp 的流式若未携带 usage，
        // 仍需从响应根的 timings 读取速度（否则界面永远看不到 tok/s）。
        val usage = chunk.optJSONObject("usage") ?: JSONObject()
        return AgentTokenUsage(
            contextTokens = usage.firstInt("total_tokens"),
            inputTokens = usage.firstInt("prompt_tokens", "input_tokens"),
            outputTokens = usage.firstInt("completion_tokens", "output_tokens"),
            reasoningTokens = usage.firstNestedInt(
                "completion_tokens_details",
                "output_tokens_details",
                childKey = "reasoning_tokens"
            ),
            cachedTokens = usage.firstNestedInt(
                "prompt_tokens_details",
                childKey = "cached_tokens"
            ) ?: usage.firstInt("cache_read_input_tokens"),
            tokensPerSecond = usage.optDouble("tokens_per_second").takeIf { it.isFinite() && it > 0 }
                // 自建 llama.cpp runtime 不返回扩展字段，速度在响应根的 timings 里
                ?: chunk.optJSONObject("timings")?.optDouble("predicted_per_second")
                    ?.takeIf { it.isFinite() && it > 0 },
            ttftMs = usage.optDouble("ttft_ms").takeIf { it.isFinite() && it > 0 }
                ?: chunk.optJSONObject("timings")?.optDouble("prompt_ms")
                    ?.takeIf { it.isFinite() && it > 0 },
        ).takeUnless { it.isEmpty }
    }

    private fun JSONObject.firstInt(vararg keys: String): Int? {
        for (key in keys) {
            if (!has(key) || isNull(key)) continue
            val raw = opt(key)
            when (raw) {
                is Number -> return raw.toInt()
                is String -> raw.toIntOrNull()?.let { return it }
            }
        }
        return null
    }

    private fun JSONObject.firstNestedInt(
        vararg parentKeys: String,
        childKey: String
    ): Int? {
        for (parentKey in parentKeys) {
            val parent = optJSONObject(parentKey) ?: continue
            parent.firstInt(childKey)?.let { return it }
        }
        return null
    }

    private fun AgentTokenUsage.toJson(): JSONObject =
        JSONObject().also { json ->
            contextTokens?.let { json.put("total_tokens", it) }
            inputTokens?.let { json.put("input_tokens", it) }
            outputTokens?.let { json.put("output_tokens", it) }
            reasoningTokens?.let { json.put("reasoning_tokens", it) }
            cachedTokens?.let { json.put("cached_tokens", it) }
            // 速度与首字延迟必须一并序列化：下游（AgentLoop → UI）正是从这里取值，
            // 漏掉这两个字段会让界面永远显示不出 tok/s（2026-09-27 日志实证定位）。
            tokensPerSecond?.let { json.put("tokens_per_second", it) }
            ttftMs?.let { json.put("ttft_ms", it) }
        }

    private fun String.compactError(): String =
        replace('\n', ' ')
            .replace('\r', ' ')
            .let { if (it.length > MAX_ERROR_CHARS) it.take(MAX_ERROR_CHARS) + "..." else it }
}
