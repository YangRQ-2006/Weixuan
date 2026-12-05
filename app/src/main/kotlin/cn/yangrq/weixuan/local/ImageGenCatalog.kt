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
 * 权重本身是端上 `qairt-converter` + `qnn-context-binary-generator` 现场转出来的（v81 架构），
 * 没有官方分发源；0.0.8 起由本项目在 GitHub 上单独维护一个**模型 Release**
 * （`npu-models-v1`，`--latest=false`，和 App 版本发版完全隔离），
 * 市场页对它负责「**发现 · 下载 · 体检 · 说明**」四件事：
 * 四个文件按精确字节数核对，缺哪个、下到哪一步都直接写出来。
 */
data class ImageGenFile(
    val name: String,
    /** 精确字节数，以 Release 资产为准；缺失判定与进度计算都用它。 */
    val bytes: Long,
    /** 该文件对应的子网，展示用。 */
    val role: String,
    /** 可选件：缺了不影响 512 出图，只是少一项能力（当前只有超分）。 */
    val optional: Boolean = false,
    /** 发布资产的 SHA-256；空串表示不校验（旧文件兼容）。 */
    val sha256: String = "",
) {
    /** 展示用的整数 MB。 */
    val sizeMb: Long get() = bytes / 1024 / 1024
}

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

    /** 权重 Release：与 App 版本分别维护，`--latest=false`，不会被版本更新逻辑选中。 */
    const val ASSET_TAG = "npu-models-v1"
    const val REPO = "YangRQ-2006/Weixuan"
    const val ASSET_BASE = "https://github.com/$REPO/releases/download/$ASSET_TAG"

    /** 下载批次的 key（模型市场按它读进度）。必装件与超分件分开管理。 */
    fun batchKey(modelId: String): String = "img:$modelId"

    /** 超分件单独一条下载：105MB 的可选件不该和 2GB 主权重绑在一起。 */
    fun upscalerBatchKey(modelId: String): String = "img:$modelId:esr"

    fun assetUrl(file: ImageGenFile): String = "$ASSET_BASE/${file.name}"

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
                ImageGenFile(
                    name = "unet.bin",
                    bytes = 1_732_532_912L,
                    role = "UNet · DreamShaper 8 去噪",
                    sha256 = "eee660edde16536f502598596c9ce8a3b893743301cd20ca65626b5e2f4d8f60",
                ),
                ImageGenFile(
                    name = "text_encoder.bin",
                    bytes = 248_808_120L,
                    role = "CLIP 文本编码",
                    sha256 = "e32cd0763f4e60d10982b502f8fc1bd70c8426dd3fadbf7c595b12f30e19ba27",
                ),
                ImageGenFile(
                    name = "vae.bin",
                    bytes = 124_079_576L,
                    role = "VAE 解码",
                    sha256 = "17e973d53b10d6cbfa99999e35e610217e649e19222fad5cef8e76a164d9e74f",
                ),
                // 可选：装了才能出 1024 / 2048
                ImageGenFile(
                    name = "esrgan.bin",
                    bytes = 104_588_376L,
                    role = "Real-ESRGAN x4 超分",
                    optional = true,
                    sha256 = "40d587de5fd874659dbc0c9ba1d3eeb505d703c54bd1722b730220b365880163",
                ),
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
     * 门槛取 98%：正常下载走完是**精确字节数**，只有旧版本转换、体积差几百 KB 的
     * 历史文件才需要容差；真传到一半中断的体积差得远，一定判不完整。
     */
    fun inspect(context: Context, model: ImageGenModel): List<ImageGenFileState> {
        val dir = dir(context)
        return model.files.map { f ->
            val bytes = File(dir, f.name).let { if (it.isFile) it.length() else 0L }
            val complete = bytes > 0 && (f.bytes <= 0 || bytes >= f.bytes * 98 / 100)
            ImageGenFileState(f, bytes, complete)
        }
    }

    /** 缺失的文件（可选件也算，`includeOptional=false` 时只返回必装件）。 */
    fun missing(
        context: Context,
        model: ImageGenModel,
        includeOptional: Boolean = true,
    ): List<ImageGenFile> {
        val states = inspect(context, model).associateBy { it.file.name }
        return model.files
            .filter { includeOptional || !it.optional }
            .filter { states[it.name]?.complete != true }
    }

    /** 把模型文件翻译成下载任务（URL 指向 Release 资产，镜像由下载器测速决定）。 */
    fun specs(context: Context, model: ImageGenModel, files: List<ImageGenFile>): List<AssetSpec> {
        val dir = dir(context)
        return files.map { f ->
            AssetSpec(
                name = f.name,
                url = assetUrl(f),
                bytes = f.bytes,
                sha256 = f.sha256,
                target = File(dir, f.name),
            )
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
