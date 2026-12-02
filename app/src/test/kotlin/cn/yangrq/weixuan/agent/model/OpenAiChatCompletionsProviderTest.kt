package cn.yangrq.weixuan.agent.model

import com.sun.net.httpserver.HttpServer
import cn.yangrq.weixuan.agent.runtime.AgentRunController
import java.io.OutputStream
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenAiChatCompletionsProviderTest {
    @Test
    fun thinkingStreamsBeforeDoneAndClosesBeforeTheUsageTail() {
        val firstDelta = CountDownLatch(1)
        val textEnded = CountDownLatch(1)
        val endedBeforeTail = AtomicBoolean(false)
        withSseServer(
            body = "",
            writeBody = { output ->
                output.write(sseChunk(JSONObject().put("reasoning_content", "先分析，")).toByteArray())
                output.flush()
                check(firstDelta.await(5, TimeUnit.SECONDS))
                output.write(sseChunk(
                    JSONObject().put("reasoning_content", "再回答。").put("content", "最终答案"),
                    finishReason = "stop",
                ).toByteArray())
                output.flush()
                endedBeforeTail.set(textEnded.await(5, TimeUnit.SECONDS))
                check(endedBeforeTail.get())
                output.write((usageChunk(JSONObject().put("total_tokens", 18)) + "data: [DONE]\n\n").toByteArray())
            },
        ) { baseUrl ->
            val events = mutableListOf<ProviderEvent>()
            val response = OpenAiChatCompletionsProvider.complete(providerRequest(baseUrl), AgentRunController()) { event ->
                events += event
                if (event is ProviderEvent.BlockDelta && event.kind == AssistantBlockKind.THINKING) {
                    firstDelta.countDown()
                }
                if (event is ProviderEvent.BlockEnd && event.kind == AssistantBlockKind.TEXT) {
                    textEnded.countDown()
                }
            }

            assertEquals("先分析，再回答。", response.assistantMessage.getString("reasoning_content"))
            assertTrue(endedBeforeTail.get())
            assertEquals("最终答案", response.assistantMessage.getString("content"))
            assertEquals(listOf("先分析，", "再回答。"), events.filterIsInstance<ProviderEvent.BlockDelta>()
                .filter { it.kind == AssistantBlockKind.THINKING }.map { it.delta })
            assertEquals(listOf(AssistantBlockKind.THINKING, AssistantBlockKind.TEXT),
                events.filterIsInstance<ProviderEvent.BlockEnd>().map { it.kind })
            assertEquals(18, events.filterIsInstance<ProviderEvent.Usage>().single().usage.contextTokens)
        }
    }

    @Test
    fun reasoningAliasesAndStructuredDetailsDisplayOnceWithoutOpaqueFields() {
        val body = buildString {
            append(sseChunk(JSONObject().put("reasoning_content", "第一段")
                .put("reasoning", "第一段").put("reasoning_details", JSONArray().put(
                    JSONObject().put("type", "reasoning.text").put("text", "第一段"),
                ))))
            append(sseChunk(JSONObject().put("reasoning_content", JSONObject.NULL).put("reasoning", "第二段")))
            append(sseChunk(JSONObject().put("reasoning_content", "").put("reasoning", JSONObject.NULL)
                .put("reasoning_details", JSONArray()
                    .put(JSONObject().put("type", "reasoning.text").put("text", "第三段").put("signature", "opaque-signature"))
                    .put(JSONObject().put("type", "reasoning.encrypted").put("data", "opaque-data"))
                    .put(JSONObject().put("type", "reasoning.summary").put("summary", "摘要")))))
            append(sseChunk(JSONObject().put("content", "答案"), finishReason = "stop"))
            append("data: [DONE]\n\n")
        }
        withSseServer(body) { baseUrl ->
            val events = mutableListOf<ProviderEvent>()
            val response = OpenAiChatCompletionsProvider.complete(providerRequest(baseUrl), AgentRunController(), events::add)

            assertEquals("第一段第二段第三段摘要", response.assistantMessage.getString("reasoning_content"))
            assertEquals(listOf("第一段", "第二段", "第三段摘要"), events.filterIsInstance<ProviderEvent.BlockDelta>()
                .filter { it.kind == AssistantBlockKind.THINKING }.map { it.delta })
            assertEquals("第一段第二段第三段摘要", events.filterIsInstance<ProviderEvent.BlockEnd>()
                .single { it.kind == AssistantBlockKind.THINKING }.content)
        }
    }

    @Test
    fun multilineDataFramesPreserveThinkingAndText() {
        val payload = JSONObject().put("choices", JSONArray().put(JSONObject().put("delta", JSONObject()
            .put("reasoning_content", "分析\n继续").put("content", "答案")))).toString(2)
        val body = ": keepalive\r\n\r\n" +
            payload.lines().joinToString("\r\n") { "data: $it" } + "\r\n\r\ndata: [DONE]\r\n\r\n"
        withSseServer(body) { baseUrl ->
            val response = OpenAiChatCompletionsProvider.complete(providerRequest(baseUrl), AgentRunController())
            assertEquals("分析\n继续", response.assistantMessage.getString("reasoning_content"))
            assertEquals("答案", response.assistantMessage.getString("content"))
        }
    }

    @Test
    fun completeParsesTextDeltasWithDoneSentinel() {
        val body = buildString {
            append(sseChunk(JSONObject().put("content", "Hel")))
            append(sseChunk(JSONObject().put("content", "lo"), finishReason = "stop"))
            append("data: [DONE]\n\n")
        }

        withSseServer(body) { baseUrl ->
            val events = mutableListOf<ProviderEvent>()
            val response = OpenAiChatCompletionsProvider.complete(
                request = providerRequest(baseUrl),
                runController = AgentRunController(),
                onEvent = events::add
            )

            assertEquals("Hello", response.assistantMessage.getString("content"))
            assertEquals(
                "Hello",
                events.filterIsInstance<ProviderEvent.BlockDelta>()
                    .filter { it.kind == AssistantBlockKind.TEXT }
                    .joinToString("") { it.delta }
            )
        }
    }

    @Test
    fun completeSplitsVisibleBlocksWhenDeltaTypeChanges() {
        val body = buildString {
            append(sseChunk(JSONObject().put("reasoning_content", "先分析")))
            append(sseChunk(JSONObject().put("content", "先说明")))
            append(sseChunk(JSONObject().put("reasoning_content", "再确认")))
            append(sseChunk(JSONObject().put("content", "最终回答"), finishReason = "stop"))
            append("data: [DONE]\n\n")
        }

        withSseServer(body) { baseUrl ->
            val events = mutableListOf<ProviderEvent>()
            OpenAiChatCompletionsProvider.complete(
                request = providerRequest(baseUrl),
                runController = AgentRunController(),
                onEvent = events::add,
            )

            assertEquals(
                listOf(
                    "start:THINKING:0",
                    "delta:THINKING:0:先分析",
                    "end:THINKING:0",
                    "start:TEXT:1",
                    "delta:TEXT:1:先说明",
                    "end:TEXT:1",
                    "start:THINKING:2",
                    "delta:THINKING:2:再确认",
                    "end:THINKING:2",
                    "start:TEXT:3",
                    "delta:TEXT:3:最终回答",
                    "end:TEXT:3",
                ),
                events.mapNotNull { event ->
                    when (event) {
                        is ProviderEvent.BlockStart -> "start:${event.kind}:${event.index}"
                        is ProviderEvent.BlockDelta -> "delta:${event.kind}:${event.index}:${event.delta}"
                        is ProviderEvent.BlockEnd -> "end:${event.kind}:${event.index}"
                        else -> null
                    }
                },
            )
        }
    }

    @Test
    fun completeAcceptsFinishReasonWhenServerClosesWithoutDone() {
        val usage = JSONObject()
            .put("prompt_tokens", 10)
            .put("completion_tokens", 2)
            .put("total_tokens", 12)
        val body = buildString {
            append(sseChunk(JSONObject().put("content", "完成")))
            append(sseChunk(null, finishReason = "stop"))
            append(usageChunk(usage))
        }

        withSseServer(body) { baseUrl ->
            val events = mutableListOf<ProviderEvent>()
            val response = OpenAiChatCompletionsProvider.complete(
                request = providerRequest(baseUrl),
                runController = AgentRunController(),
                onEvent = events::add
            )

            assertEquals("完成", response.assistantMessage.getString("content"))
            assertEquals(
                12,
                events.filterIsInstance<ProviderEvent.Usage>().single().usage.contextTokens
            )
        }
    }

    @Test
    fun completeRejectsOpenRouterMidStreamError() {
        val body = buildString {
            append(sseChunk(JSONObject().put("content", "部分内容")))
            append(
                sseErrorChunk(
                    code = 502,
                    message = "Provider disconnected unexpectedly",
                    errorType = "provider_unavailable",
                )
            )
        }

        withSseServer(body) { baseUrl ->
            val thrown = runCatching {
                OpenAiChatCompletionsProvider.complete(
                    request = providerRequest(baseUrl) {
                        it.copy(providerSourceType = "openrouter")
                    },
                    runController = AgentRunController()
                )
            }.exceptionOrNull()

            assertNotNull(thrown)
            assertTrue(thrown is IllegalStateException)
            assertTrue(thrown?.message.orEmpty().contains("Provider disconnected unexpectedly"))
            assertTrue(thrown?.message.orEmpty().contains("provider_unavailable"))
        }
    }

    @Test
    fun completeDoesNotRequestDeprecatedOpenRouterUsageOption() {
        val requestBody = AtomicReference<String>()
        val body = buildString {
            append(": OPENROUTER PROCESSING\n\n")
            append(sseChunk(JSONObject().put("content", "ok"), finishReason = "stop"))
            append("data: [DONE]\n\n")
        }

        withSseServer(body, onRequest = { requestBody.set(it) }) { baseUrl ->
            OpenAiChatCompletionsProvider.complete(
                request = providerRequest(baseUrl) {
                    it.copy(providerSourceType = "openrouter")
                },
                runController = AgentRunController(),
            )

            assertTrue(!JSONObject(requestBody.get()).has("stream_options"))
        }
    }

    @Test
    fun requestMergesSystemMessagesAtTheBeginningForStrictChatTemplates() {
        val requestBody = AtomicReference<String>()
        val body = buildString {
            append(sseChunk(JSONObject().put("content", "ok"), finishReason = "stop"))
            append("data: [DONE]\n\n")
        }

        withSseServer(body, onRequest = requestBody::set) { baseUrl ->
            val request = providerRequest(baseUrl).copy(
                messages = JSONArray()
                    .put(JSONObject().put("role", "system").put("content", "基础约束"))
                    .put(JSONObject().put("role", "user").put("content", "旧问题"))
                    .put(JSONObject().put("role", "system").put("content", "动态上下文"))
                    .put(JSONObject().put("role", "assistant").put("content", "旧回答"))
                    .put(JSONObject().put("role", "user").put("content", "当前问题")),
            )

            OpenAiChatCompletionsProvider.complete(request, AgentRunController())
        }

        val sent = JSONObject(requestBody.get()).getJSONArray("messages")
        assertEquals(listOf("system", "user", "assistant", "user"), sent.roles())
        assertEquals("基础约束\n\n动态上下文", sent.getJSONObject(0).getString("content"))
    }

    @Test
    fun completeAccumulatesChunkedToolCalls() {
        val body = buildString {
            append(sseChunk(JSONObject().put("reasoning_content", "需要调用工具。")))
            append(
                sseChunk(
                    JSONObject().put(
                        "tool_calls",
                        JSONArray().put(
                            JSONObject()
                                .put("index", 0)
                                .put("id", "call_1")
                                .put("type", "function")
                                .put(
                                    "function",
                                    JSONObject()
                                        .put("name", "term")
                                        .put("arguments", "{\"a\"")
                                )
                        )
                    )
                )
            )
            append(
                sseChunk(
                    JSONObject().put(
                        "tool_calls",
                        JSONArray().put(
                            JSONObject()
                                .put("index", 0)
                                .put(
                                    "function",
                                    JSONObject()
                                        .put("name", "inal")
                                        .put("arguments", ":1}")
                                )
                        )
                    ),
                    finishReason = "tool_calls"
                )
            )
            append("data: [DONE]\n\n")
        }

        withSseServer(body) { baseUrl ->
            val events = mutableListOf<ProviderEvent>()
            val response = OpenAiChatCompletionsProvider.complete(
                request = providerRequest(baseUrl),
                runController = AgentRunController(),
                onEvent = events::add
            )

            val toolCall = response.assistantMessage
                .getJSONArray("tool_calls")
                .getJSONObject(0)
            assertEquals("call_1", toolCall.getString("id"))
            assertEquals("terminal", toolCall.getJSONObject("function").getString("name"))
            assertEquals("{\"a\":1}", toolCall.getJSONObject("function").getString("arguments"))
            assertEquals("需要调用工具。", response.assistantMessage.getString("reasoning_content"))
            assertEquals(
                "需要调用工具。",
                events.filterIsInstance<ProviderEvent.BlockDelta>()
                    .filter { it.kind == AssistantBlockKind.THINKING }
                    .joinToString("") { it.delta }
            )
            assertEquals(2, events.filterIsInstance<ProviderEvent.BlockDelta>().count { it.kind == AssistantBlockKind.TOOL_CALL })
        }
    }

    @Test
    fun completeParsesReasoningUsageAndMergesExtraBody() {
        val usage = JSONObject()
            .put("prompt_tokens", 10)
            .put("completion_tokens", 8)
            .put("total_tokens", 18)
            .put(
                "completion_tokens_details",
                JSONObject().put("reasoning_tokens", 5)
            )
            .put(
                "prompt_tokens_details",
                JSONObject().put("cached_tokens", 3)
            )
        val body = buildString {
            append(sseChunk(JSONObject().put("reasoning_content", "先分析")))
            append(sseChunk(JSONObject().put("content", "结果"), finishReason = "stop"))
            append(usageChunk(usage))
            append("data: [DONE]\n\n")
        }

        val requestBody = AtomicReference<String>()
        withSseServer(body, onRequest = { requestBody.set(it) }) { baseUrl ->
            val events = mutableListOf<ProviderEvent>()
            val response = OpenAiChatCompletionsProvider.complete(
                request = providerRequest(
                    baseUrl = baseUrl,
                    configTransform = {
                        it.copy(
                            thinkingEnabled = true,
                            extraBodyJson = """{"enable_thinking":false,"thinking_budget":50}"""
                        )
                    }
                ),
                runController = AgentRunController(),
                onEvent = events::add
            )

            assertEquals("结果", response.assistantMessage.getString("content"))
            assertEquals("先分析", response.assistantMessage.getString("reasoning_content"))
            val parsedUsage = events.filterIsInstance<ProviderEvent.Usage>().single().usage
            assertEquals(18, parsedUsage.contextTokens)
            assertEquals(10, parsedUsage.inputTokens)
            assertEquals(8, parsedUsage.outputTokens)
            assertEquals(5, parsedUsage.reasoningTokens)
            assertEquals(3, parsedUsage.cachedTokens)

            val request = JSONObject(requestBody.get())
            assertEquals(false, request.getBoolean("enable_thinking"))
            assertEquals(50, request.getInt("thinking_budget"))
            assertTrue(
                request.getJSONObject("stream_options").getBoolean("include_usage")
            )
        }
    }

    @Test
    fun completeRejectsStreamThatEndsBeforeDone() {
        val body = sseChunk(JSONObject().put("content", "partial"))

        withSseServer(body) { baseUrl ->
            val thrown = runCatching {
                OpenAiChatCompletionsProvider.complete(
                    request = providerRequest(baseUrl),
                    runController = AgentRunController()
                )
            }.exceptionOrNull()

            assertNotNull(thrown)
            assertTrue(thrown is IllegalStateException)
            assertTrue(thrown?.message.orEmpty().contains("未正常结束"))
        }
    }

    @Test
    fun completeBuildsDeepSeekThinkingRequest() {
        val requestBody = AtomicReference<String>()
        val body = buildString {
            append(sseChunk(JSONObject().put("content", "ok"), finishReason = "stop"))
            append("data: [DONE]\n\n")
        }

        withSseServer(body, onRequest = { requestBody.set(it) }) { baseUrl ->
            OpenAiChatCompletionsProvider.complete(
                request = providerRequest(baseUrl) {
                    it.copy(
                        providerSourceType = "deepseek",
                        model = "deepseek-v4-pro",
                        thinkingEnabled = true,
                        reasoningEffort = cn.yangrq.weixuan.data.model.ReasoningEffort.HIGH,
                    )
                },
                runController = AgentRunController(),
            )

            val request = JSONObject(requestBody.get())
            assertEquals("enabled", request.getJSONObject("thinking").getString("type"))
            assertEquals("high", request.getString("reasoning_effort"))
        }
    }

    @Test
    fun completeBuildsKimiPreservedThinkingRequest() {
        val requestBody = AtomicReference<String>()
        val body = buildString {
            append(sseChunk(JSONObject().put("content", "ok"), finishReason = "stop"))
            append("data: [DONE]\n\n")
        }

        withSseServer(body, onRequest = { requestBody.set(it) }) { baseUrl ->
            OpenAiChatCompletionsProvider.complete(
                request = providerRequest(baseUrl) {
                    it.copy(
                        providerSourceType = "moonshot",
                        model = "kimi-k2.6",
                        thinkingEnabled = true,
                    )
                },
                runController = AgentRunController(),
            )

            val thinking = JSONObject(requestBody.get()).getJSONObject("thinking")
            assertEquals("enabled", thinking.getString("type"))
            assertEquals("all", thinking.getString("keep"))
        }
    }

    @Test
    fun localNoThinkDoesNotMutateOrAccumulateInSharedHistory() {
        val messages = JSONArray().put(JSONObject().put("role", "user").put("content", "hi"))
        val bodies = mutableListOf<String>()
        val body = buildString {
            append(sseChunk(JSONObject().put("content", "ok"), finishReason = "stop"))
            append("data: [DONE]\n\n")
        }

        withSseServer(body, onRequest = bodies::add) { baseUrl ->
            val request = providerRequest(baseUrl).copy(messages = messages)
            OpenAiChatCompletionsProvider.complete(request, AgentRunController())
            OpenAiChatCompletionsProvider.complete(request, AgentRunController())
        }

        // 调用方持有的历史不能被原地追加 /no_think，否则每轮都会重复累积。
        assertEquals("hi", messages.getJSONObject(0).getString("content"))
        val sent = bodies.map { JSONObject(it).getJSONArray("messages").getJSONObject(0).getString("content") }
        assertEquals(listOf("hi /no_think", "hi /no_think"), sent)
        assertTrue(sent.all { it.count { part -> part == '/' } == 1 && it.contains("/no_think") })
    }

    @Test
    fun localToolNameRequiredEnumSurviveCompaction() {
        // 回归：压缩只允许动 description，name / required / enum / default 必须原样保留；
        // 关键工具的用法说明（terminal / 读屏）不能按字符数硬切。
        fun functionTool(
            name: String,
            description: String,
            properties: JSONObject,
            required: JSONArray,
        ): JSONObject = JSONObject()
            .put("type", "function")
            .put(
                "function",
                JSONObject()
                    .put("name", name)
                    .put("description", description)
                    .put("parameters", JSONObject()
                        .put("type", "object")
                        .put("properties", properties)
                        .put("required", required)),
            )

        val terminalDescription =
            "管理终端会话。environment=android 执行 Android 系统命令；environment=linux 在 Linux 工具环境执行。" +
                "action=open 建立会话并返回 session_id，action=exec 在会话中执行。长命令用 async=true。" +
                "常驻服务用 daemon_start/daemon_list/daemon_logs/daemon_stop，不要用 nohup 或 &。"
        val tapDescription =
            "点击指定观察快照中的 UI 节点。index 与 observation_id 必须来自同一次最近的 observe_screen；" +
                "若观察已过期，先重新观察，不要复用旧节点；执行前会确认无障碍服务已连接。" +
                "节点文本被截断但语义仍有效时优先提高 max_nodes，不要为了看全文改用坐标点击。" +
                "需要长按或滑动时分别改用 long_press_element 与 swipe，同样必须带上同一次观察的 observation_id。" +
                "动作结果会附带 after 新界面，screen_changed=false 表示可能未生效，应换目标而不是原样重放。" +
                "补充说明：点击不可逆控件（删除、支付、发送）前先用一句话确认用户意图。"
        val tools = JSONArray()
            .put(
                functionTool(
                    name = "terminal",
                    description = terminalDescription,
                    properties = JSONObject().put(
                        "action",
                        JSONObject()
                            .put("type", "string")
                            .put("enum", JSONArray().put("open").put("exec"))
                            .put("description", "open 建立会话，exec 在会话中执行。"),
                    ),
                    required = JSONArray().put("action"),
                ),
            )
            .put(
                functionTool(
                    name = "tap_element",
                    description = tapDescription,
                    properties = JSONObject().put(
                        "coordinate_space",
                        AgentToolSchema.coordinateSpace(),
                    ),
                    required = JSONArray().put("index"),
                ),
            )

        var captured: JSONObject? = null
        withSseServer(
            body = sseChunk(JSONObject().put("content", "ok"), finishReason = "stop") + "data: [DONE]\n\n",
            onRequest = { captured = JSONObject(it) },
        ) { baseUrl ->
            OpenAiChatCompletionsProvider.complete(
                providerRequest(baseUrl).copy(tools = tools),
                AgentRunController(),
            )
        }

        val sent = captured!!.getJSONArray("tools")
        fun strings(array: JSONArray): List<String> = (0 until array.length()).map { array.getString(it) }
        assertEquals(listOf("terminal", "tap_element"), (0 until sent.length()).map {
            sent.getJSONObject(it).getJSONObject("function").getString("name")
        })
        val terminal = sent.getJSONObject(0).getJSONObject("function")
        // 关键工具保留整段用法说明
        assertEquals(terminalDescription, terminal.getString("description"))
        val terminalParams = terminal.getJSONObject("parameters")
        assertEquals(listOf("action"), strings(terminalParams.getJSONArray("required")))
        assertEquals(
            listOf("open", "exec"),
            strings(terminalParams.getJSONObject("properties").getJSONObject("action").getJSONArray("enum")),
        )
        assertEquals(
            "open 建立会话，exec 在会话中执行。",
            terminalParams.getJSONObject("properties").getJSONObject("action").getString("description"),
        )

        val tap = sent.getJSONObject(1).getJSONObject("function")
        val tapText = tap.getString("description")
        assertTrue("非关键工具应被压缩：${tapText.length}", tapText.length <= 200)
        assertTrue("截断必须落在句子边界", tapText.endsWith("。"))
        assertTrue(tapText.startsWith("点击指定观察快照中的 UI 节点。"))
        assertTrue(tapDescription.startsWith(tapText))
        val coordinate = tap.getJSONObject("parameters").getJSONObject("properties")
            .getJSONObject("coordinate_space")
        assertEquals("screenshot", coordinate.getString("default"))
        assertEquals(listOf("screenshot", "screen"), strings(coordinate.getJSONArray("enum")))
    }

    private fun providerRequest(
        baseUrl: String,
        configTransform: (AgentModelClient.ModelConfig) -> AgentModelClient.ModelConfig = { it }
    ): ProviderRequest =
        ProviderRequest(
            config = configTransform(
                AgentModelClient.ModelConfig(
                    providerSourceType = "custom",
                    baseUrl = baseUrl,
                    apiKey = "test-key",
                    model = "test-model",
                    systemPrompt = "",
                    terminalTools = true
                )
            ),
            messages = JSONArray().put(JSONObject().put("role", "user").put("content", "hi")),
            tools = JSONArray()
        )

    private fun sseChunk(delta: JSONObject?, finishReason: String? = null): String {
        val choice = JSONObject()
            .put("delta", delta ?: JSONObject.NULL)
            .put("finish_reason", finishReason ?: JSONObject.NULL)
        return "data: ${JSONObject().put("choices", JSONArray().put(choice))}\n\n"
    }

    private fun usageChunk(usage: JSONObject): String =
        "data: ${JSONObject().put("choices", JSONArray()).put("usage", usage)}\n\n"

    private fun sseErrorChunk(
        code: Int,
        message: String,
        errorType: String,
    ): String =
        "data: ${JSONObject()
            .put("error", JSONObject()
                .put("code", code)
                .put("message", message)
                .put("metadata", JSONObject().put("error_type", errorType)))
            .put("choices", JSONArray().put(
                JSONObject()
                    .put("delta", JSONObject().put("content", ""))
                    .put("finish_reason", "error")
            ))}\n\n"

    private fun withSseServer(
        body: String,
        onRequest: (String) -> Unit = {},
        writeBody: ((OutputStream) -> Unit)? = null,
        block: (String) -> Unit
    ) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val executor = Executors.newSingleThreadExecutor()
        server.executor = executor
        server.createContext("/chat/completions") { exchange ->
            onRequest(exchange.requestBody.use { input ->
                input.readBytes().toString(Charsets.UTF_8)
            })
            val bytes = body.toByteArray(Charsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "text/event-stream")
            exchange.sendResponseHeaders(200, if (writeBody == null) bytes.size.toLong() else 0)
            exchange.responseBody.use { output ->
                if (writeBody == null) output.write(bytes) else writeBody(output)
            }
        }
        server.start()
        try {
            block("http://127.0.0.1:${server.address.port}")
        } finally {
            server.stop(0)
            executor.shutdownNow()
        }
    }

    private fun JSONArray.roles(): List<String> =
        (0 until length()).map { index -> getJSONObject(index).getString("role") }
}
