package cn.yangrq.weixuan.local

import android.content.Context
import java.io.File

/**
 * **端侧生图模型**——「模型市场 · 生图模型」分区的数据源。
 *
 * 与 [LocalModelCatalog]（GGUF 语言模型）刻意分成两个目录，因为两类模型的运行方式完全不同：
 *  · 语言模型 = 单个 GGUF 文件，交给 llama/GenieX，可下载、可多选、可共存
 *  · 生图模型 = 一组按固定 shape 预编译的 QNN context（TE + UNet + VAE），由 [NpuImageEngine]
 *    整体加载，缺一个文件就整条链路不可用
 *
 * 所以这里不用 `LocalCatalogModel` 的单文件 + DownloadManager 模型：生图权重是端上
 * `qairt-converter` + `qnn-context-binary-generator` 现场转出来的（v81 架构），
 * 没有可直链的分发源，市场页对它的职责是「**发现 · 体检 · 说明**」，
 * 而不是下载——文件状态按真实字节数逐个核对，缺哪个直接写出来。
 */
data class ImageGenFile(
    val name: String,
    /** 预期体积（MB），用于判断「文件在但没传完」。 */
    val sizeMb: Long,
    /** 该文件对应的子网，展示用。 */
    val role: String,
    /** 可选件：缺了不影响 512 出图，只是少一项能力（当前只有超分）。 */
    val optional: Boolean = false,
)

data class ImageGenModel(
    val id: String,
    val title: String,
    val tagline: String,
    val summary: String,
    /** 原生出图分辨率（context 按此 shape 编译，改分辨率必须重转）。 */
    val resolution: Int,
    val files: List<ImageGenFile>,
    /** 加速后端，展示用。 */
    val backend: String,
    /** 实测单步 UNet 耗时（秒），展示用。 */
    val stepSeconds: Float,
) {
    /** 必装件（缺任一即视为不可用）。 */
    val requiredFiles: List<ImageGenFile> get() = files.filterNot { it.optional }

    val sizeMb: Long get() = requiredFiles.sumOf { it.sizeMb }

    /** 可选件（超分）的体积，展示用。 */
    val optionalSizeMb: Long get() = files.filter { it.optional }.sumOf { it.sizeMb }

    /** 与 [NpuImageEngine] 的可用性判定同源：三个文件都存在且非空。 */
    fun installedBytes(context: Context): Long {
        val dir = ImageGenCatalog.dir(context)
        return files.sumOf { f -> File(dir, f.name).let { if (it.isFile) it.length() else 0L } }
    }
}

/** 单个文件的体检结果。 */
data class ImageGenFileState(
    val file: ImageGenFile,
    val bytes: Long,
    /** 完整 / 未就位 / 体积不符（传到一半） */
    val complete: Boolean,
)

object ImageGenCatalog {

    /** 生成用的 context 图名（重转时必须保持一致，见 docs/NPU_IMAGE_GENERATION.md）。 */
    private const val GRAPH_TE = "te2_16"
    private const val GRAPH_UNET = "unet_f16p"
    private const val GRAPH_VAE = "vae16"

    val MODELS: List<ImageGenModel> = listOf(
        ImageGenModel(
            id = "sd15-npu-512",
            title = "DreamShaper 8 · SD1.5 架构 · NPU fp16",
            tagline = "骁龙 NPU 全流程 · 512² 约 25 秒 · DPM++ 2M",
            summary = "DreamShaper 8 的三个子网全部编译成 Hexagon HTP v81 的 QNN context，在 NPU 上" +
                "依次执行：CLIP 文本编码（$GRAPH_TE）→ UNet 24 步 DPM++ 2M · Karras 去噪（$GRAPH_UNET）→ " +
                "VAE 解码（$GRAPH_VAE）。全程不离端，出图约 25 秒（含 2GB 权重加载则约 45 秒）。" +
                "分辨率固定 512×512：context 按固定 shape 编译，UNet 的 latent 只能是 4×64×64，" +
                "换尺寸必须重新转换；1024²/2048² 由 Real-ESRGAN x4 超分补齐。" +
                "注意：与语言模型互斥——出图前自动停 LLM 腾出 2GB，出图后自动恢复。",
            resolution = 512,
            files = listOf(
                ImageGenFile("unet.bin", 1652, "UNet · DreamShaper 8 去噪"),
                ImageGenFile("text_encoder.bin", 237, "CLIP 文本编码"),
                ImageGenFile("vae.bin", 118, "VAE 解码"),
                // 可选：装了才能出 1024 / 2048
                ImageGenFile("esrgan.bin", 100, "Real-ESRGAN x4 超分", optional = true),
            ),
            backend = "Hexagon HTP v81",
            stepSeconds = 0.62f,
        ),
    )

    fun find(id: String): ImageGenModel? = MODELS.firstOrNull { it.id == id }

    /** 与引擎同一个目录：`<外部 App 专属目录>/models/sd/npu/`。 */
    fun dir(context: Context): File = NpuImageEngine.modelDir(context)

    /**
     * 逐文件体检。
     *
     * 判定「完整」的门槛取预期体积的 95%：context 的实际字节数与转换参数有关，
     * 用等值比较会误报；95% 既能拦住传到一半（传输中断通常只写了几百 MB），
     * 又不会因为版本差几百 KB 就判失败。
     */
    fun inspect(context: Context, model: ImageGenModel): List<ImageGenFileState> {
        val dir = dir(context)
        return model.files.map { f ->
            val bytes = File(dir, f.name).let { if (it.isFile) it.length() else 0L }
            val expect = f.sizeMb * 1024L * 1024L
            ImageGenFileState(f, bytes, bytes > 0 && bytes >= expect * 95 / 100)
        }
    }

    fun isInstalled(context: Context, model: ImageGenModel): Boolean =
        inspect(context, model).filterNot { it.file.optional }.all { it.complete }

    /** 超分件是否就位（决定能否出 1024 / 2048）。 */
    fun hasUpscaler(context: Context, model: ImageGenModel): Boolean =
        inspect(context, model).any { it.file.optional && it.complete }

    /** 已就位的文件数（用于列表行的「2/3 文件」提示，只数必装件）。 */
    fun presentCount(context: Context, model: ImageGenModel): Int =
        inspect(context, model).count { it.bytes > 0 && !it.file.optional }
}
