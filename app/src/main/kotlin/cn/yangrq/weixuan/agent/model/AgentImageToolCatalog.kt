package cn.yangrq.weixuan.agent.model

import org.json.JSONArray
import org.json.JSONObject

/**
 * 本地图像生成工具（GPU / Vulkan 后端）。
 *
 * 注意：该工具会**独占内存**——执行期间 LLM 服务会被停止，
 * 工具返回前自动恢复。模型不应高频调用它（单次出图通常需数秒到数十秒）。
 */
internal object AgentImageToolCatalog {

    fun appendTo(tools: JSONArray, enabled: Boolean = true) {
        if (!enabled) return
        tools.put(
            AgentToolSchema.function(
                name = "generate_image",
                description = "在本机端侧生成图片（生成图片 / 画图 / 生图 / 插画 / 壁纸 / 配图）。" +
                    "Generate an image locally on the device (Hexagon NPU when NPU weights " +
                    "are installed, otherwise Adreno Vulkan). " +
                    "Expensive: tens of seconds, and it temporarily suspends the conversation model " +
                    "to free memory (restored before this tool returns). " +
                    "Use only when the user explicitly asks for an image/illustration/picture, " +
                    "not for thumbnails, icons, or decoration. Returns the saved PNG path and its size.",
                parameters = JSONObject()
                    .put("type", "object")
                    .put(
                        "properties",
                        JSONObject()
                            .put(
                                "prompt",
                                JSONObject()
                                    .put("type", "string")
                                    .put("minLength", 1)
                                    .put("maxLength", 1000)
                                    .put("description", "Image description. Be specific: subject, style, lighting, composition. " +
                                        "MUST be written in ENGLISH — the on-device CLIP text encoder only " +
                                        "understands English, so a Chinese prompt is silently dropped and the " +
                                        "picture will not match what you describe. Translate the user's Chinese " +
                                        "request into a concise English prompt yourself, then call this tool " +
                                        "with the English text. Keep it under 40 words (~75 tokens): the text " +
                                        "encoder is fixed at 77 tokens and anything beyond is cut off. " +
                                        "Good shape: subject + action + setting + lighting + lens/style " +
                                        "(e.g. \"a red fox curled asleep in fresh snow, pine forest at dawn, " +
                                        "soft rim light, 85mm photo, shallow depth of field\")."),
                            )
                            .put(
                                "negative_prompt",
                                JSONObject()
                                    .put("type", "string")
                                    .put("maxLength", 500)
                                    .put("description", "Optional things to avoid (e.g. blurry, watermark, extra fingers). " +
                                        "Omit to use the built-in quality negative prompt; pass \"none\" " +
                                        "to run with no negative prompt at all."),
                            )
                            .put(
                                "upscale",
                                JSONObject()
                                    .put("type", "integer")
                                    .put("enum", JSONArray().put(1).put(2).put(4))
                                    .put(
                                        "description",
                                        "Output resolution multiplier. 1 = 512x512 (fastest), " +
                                            "2 = 1024x1024, 4 = 2048x2048. 2 and 4 run a local " +
                                            "Real-ESRGAN pass on the NPU and add a few seconds; " +
                                            "omit it to use the user's setting (设置 → 生图 → 清晰度). " +
                                            "Pass 4 only when the user explicitly asks for " +
                                            "high-resolution / wallpaper / print.",
                                    ),
                            )
                            .put(
                                "ratio",
                                JSONObject()
                                    .put("type", "string")
                                    .put("enum", JSONArray().put("1:1").put("4:3").put("3:4").put("16:9").put("9:16"))
                                    .put(
                                        "description",
                                        "Aspect ratio of the saved image, e.g. 16:9 for wallpaper or " +
                                            "9:16 for a phone lock screen. The frame is center-cropped " +
                                            "after upscaling. Omit it to use the user's setting " +
                                            "(设置 → 生图 → 图片比例).",
                                    ),
                            )
                            .put(
                                "steps",
                                JSONObject()
                                    .put("type", "integer")
                                    .put("minimum", 4)
                                    .put("maximum", 40)
                                    .put("description", "Sampling steps; default 24. Fewer steps are faster but coarser. " +
                                        "28-32 only pays off for dense detail; beyond 32 the gain is invisible."),
                            )
                            .put(
                                "cfg_scale",
                                JSONObject()
                                    .put("type", "number")
                                    .put("minimum", 1.0)
                                    .put("maximum", 20.0)
                                    .put("description", "Prompt adherence; default 7. Higher follows the prompt more strictly."),
                            )
                            .put(
                                "seed",
                                JSONObject()
                                    .put("type", "integer")
                                    .put("description", "Optional random seed for reproducibility; omit for random."),
                            ),
                    )
                    .put("required", JSONArray().put("prompt")),
            ),
        )
    }
}
