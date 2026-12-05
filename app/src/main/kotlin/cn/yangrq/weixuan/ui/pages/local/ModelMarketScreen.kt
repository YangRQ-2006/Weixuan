package cn.yangrq.weixuan.ui.pages.local

import android.os.StatFs
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalContext
import cn.yangrq.weixuan.local.AssetBatchState
import cn.yangrq.weixuan.local.AssetDownloads
import cn.yangrq.weixuan.local.AssetStatus
import cn.yangrq.weixuan.local.DownloadState
import cn.yangrq.weixuan.local.ImageGenCatalog
import cn.yangrq.weixuan.local.ImageGenFileState
import cn.yangrq.weixuan.local.ImageGenModel
import cn.yangrq.weixuan.local.LocalCatalogModel
import cn.yangrq.weixuan.local.LocalModelCatalog
import cn.yangrq.weixuan.local.LocalSettings
import cn.yangrq.weixuan.local.ModelDownloadStatus
import cn.yangrq.weixuan.local.ModelTier
import cn.yangrq.weixuan.ui.components.EtaArrowPreference
import cn.yangrq.weixuan.ui.components.EtaCard
import cn.yangrq.weixuan.ui.components.EtaPreferenceColors
import cn.yangrq.weixuan.ui.components.EtaPreferenceDefaults
import cn.yangrq.weixuan.ui.components.EtaPreferenceDivider
import cn.yangrq.weixuan.ui.components.EtaPreferenceGroup
import cn.yangrq.weixuan.ui.components.EtaPreferenceGroupTitle
import cn.yangrq.weixuan.ui.components.EtaPreferenceIcon
import cn.yangrq.weixuan.ui.components.EtaPreferenceRow
import cn.yangrq.weixuan.ui.components.EtaTextButton
import cn.yangrq.weixuan.ui.components.ItemDescriptionDialog
import cn.yangrq.weixuan.ui.components.MiuixScaffoldPage
import cn.yangrq.weixuan.ui.design.XuanColors
import cn.yangrq.weixuan.ui.design.XuanGlyphType
import cn.yangrq.weixuan.ui.design.XuanShape
import cn.yangrq.weixuan.ui.design.XuanSpace
import cn.yangrq.weixuan.ui.design.XuanStroke
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** 进度条粗细：3dp 比发丝线更醒目，又不会抢过文字层级。 */
private val PROGRESS_TRACK_HEIGHT = 3.dp

/**
 * **模型市场**（2026-10-04 从 `LocalModelScreen` 剥离；2026-12-03 重排）。
 *
 * 本次重排解决的三个问题：
 *  1. **主推不显眼**：Spark 本机实测最优，却混在 主力 档第 5 行。现在单独置顶一张大卡，
 *     列出体积 / 速度 / 上下文三项硬指标，下载入口留在卡内。
 *  2. **说明太抢眼**：原来每行塞整段介绍，行高 4~6 行、满屏长句，模型之间看不出差别。
 *     现在列表行只留「名称 + 一行标语 + 体积」，完整说明收进长按弹出的详情。
 *  3. **条目过多**：20 个条目里一半是被同门新一代取代的旧模型，现已精简到 9 个。
 *
 * 视觉仍沿用微玄的「通栏分区 + 发丝墨线 + 玄紫竖签」，只有主推卡允许一次强调色。
 */
@Composable
internal fun ModelMarketScreen(
    onBack: () -> Unit,
    onOpenLocalModels: () -> Unit,
) {
    val appContext = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var status by remember { mutableStateOf(mapOf<String, ModelDownloadStatus>()) }
    var downloadedIds by remember { mutableStateOf(emptySet<String>()) }
    var freeMb by remember { mutableStateOf(0L) }
    var message by remember { mutableStateOf("") }
    var detailModel by remember { mutableStateOf<LocalCatalogModel?>(null) }

    /** 生图模型逐文件体检（id → 文件状态）。与语言模型的下载状态是两套东西，分开存。 */
    var imageFiles by remember { mutableStateOf(mapOf<String, List<ImageGenFileState>>()) }
    var detailImageModel by remember { mutableStateOf<ImageGenModel?>(null) }

    /** 生图权重走自研下载器（断点续传 + 换源），进度从全局状态流里取。 */
    val assetStates by AssetDownloads.states.collectAsState()

    /** 读一次下载状态。DownloadManager 查询与文件探测都放 IO，避免主线程轮询拖慢滑动。 */
    suspend fun refresh() {
        val snapshot = withContext(Dispatchers.IO) {
            val statuses = LocalModelCatalog.MODELS
                .associate { it.id to LocalModelCatalog.status(appContext, it) }
            val downloaded = LocalModelCatalog.MODELS
                .filter { LocalModelCatalog.isDownloaded(appContext, it) }
                .map { it.id }
                .toSet()
            val free = runCatching {
                val dir = LocalSettings.internalModelsDir(appContext)
                val stat = StatFs(if (dir.exists()) dir.absolutePath else appContext.filesDir.absolutePath)
                stat.availableBytes / 1024 / 1024
            }.getOrDefault(0L)
            Triple(statuses, downloaded, free)
        }
        status = snapshot.first
        downloadedIds = snapshot.second
        freeMb = snapshot.third

        // 生图模型：3 个 context 逐个 stat，文件大但只是取长度，代价可忽略。
        imageFiles = withContext(Dispatchers.IO) {
            ImageGenCatalog.MODELS.associate { it.id to ImageGenCatalog.inspect(appContext, it) }
        }
    }

    /**
     * 固定 key 的死循环 + 每轮重读 active，**不要**用 `LaunchedEffect(status)`。
     *
     * 旧写法的问题：状态 map 内容没变化时 Compose 认为状态相等、不会重启该 effect。
     * 下载刚入队时进度就是 0 字节/0%，刷新一次后 map 不变 → 协程结束 → 永久停在 0%，
     * 即使系统下载器已经把文件下完也不会再更新。改成每轮自己判断 active，始终续命。
     * 空闲时降到 3 秒一次，避免页面开着时的无谓重绘。
     */
    LaunchedEffect(Unit) {
        while (true) {
            refresh()
            val active = status.values.any {
                it.state == DownloadState.RUNNING ||
                    it.state == DownloadState.PENDING ||
                    it.state == DownloadState.PAUSED
            }
            delay(if (active) 1000L else 3000L)
        }
    }

    val recommended = LocalModelCatalog.MODELS.firstOrNull { it.recommended }
    val tiered = LocalModelCatalog.MODELS.filterNot { it.recommended }

    /**
     * 入队下载。
     *
     * 为什么要 `runCatching` + IO：`enqueue` 走 DownloadManager binder、还要建目录、写偏好，
     * 任何一步抛异常（外置目录不可用、系统下载器被限制、binder 异常）都会把主线程带崩。
     * 这里统一兜住并把原因显示在页面提示里——失败要能看见，不能让应用直接闪退。
     */
    fun startDownload(model: LocalCatalogModel) {
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { LocalModelCatalog.enqueue(appContext, model) }
            }
            message = result.fold(
                onSuccess = {
                    "已加入下载：${model.title}" +
                        if (model.multimodal) "（含视觉塔 ${fmtSize(model.companionSizeMb)}）" else ""
                },
                onFailure = { "下载启动失败：${it.message ?: it::class.java.simpleName}" },
            )
            refresh()
        }
    }

    fun cancelDownload(model: LocalCatalogModel) {
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { LocalModelCatalog.cancel(appContext, model) }
            }
            message = result.fold(
                onSuccess = { "已取消：${model.title}" },
                onFailure = { "取消失败：${it.message ?: it::class.java.simpleName}" },
            )
            refresh()
        }
    }

    /**
     * 生图权重下载：缺什么下什么。
     *
     * [includeOptional] 区分两类：主权重（unet + TE + VAE，2GB）与超分（105MB 可选件），
     * 在列表里是两条独立条目，各自有进度与暂停，互不牵连。
     */
    fun startImageDownload(model: ImageGenModel, includeOptional: Boolean = false) {
        scope.launch {
            val missing = withContext(Dispatchers.IO) {
                ImageGenCatalog.missing(appContext, model, includeOptional = includeOptional)
            }
            val key = if (includeOptional) {
                ImageGenCatalog.upscalerBatchKey(model.id)
            } else {
                ImageGenCatalog.batchKey(model.id)
            }
            if (missing.isEmpty()) {
                message = if (includeOptional) "超分件已就位" else "${model.title} 主权重已齐全"
                refresh()
                return@launch
            }
            val specs = ImageGenCatalog.specs(appContext, model, missing)
            AssetDownloads.start(key, model.title, specs)
            message = "开始下载 ${missing.joinToString("、") { it.name }}" +
                "（${fmtSize(missing.sumOf { it.bytes } / 1024 / 1024)}），测速后择优"
            refresh()
        }
    }

    fun cancelImageDownload(model: ImageGenModel, includeOptional: Boolean = false) {
        val key = if (includeOptional) {
            ImageGenCatalog.upscalerBatchKey(model.id)
        } else {
            ImageGenCatalog.batchKey(model.id)
        }
        AssetDownloads.cancel(key)
        message = "已暂停（保留已下载部分，点按续传）"
    }

    MiuixScaffoldPage(title = "模型市场", onBack = onBack) {
        // ── 主推：单独一张大卡 ────────────────────────────────────────
        recommended?.let { model ->
            item { EtaPreferenceGroupTitle("主推模型") }
            item {
                RecommendedModelCard(
                    model = model,
                    status = status[model.id],
                    downloaded = model.id in downloadedIds,
                    onDownload = { startDownload(model) },
                    onCancel = { cancelDownload(model) },
                    onOpenLocalModels = onOpenLocalModels,
                    onShowDetail = { detailModel = model },
                )
            }
        }

        // ── 分层列表：只留名称 + 一行标语 + 体积 ──────────────────────
        ModelTier.values().forEach { tier ->
            val models = tiered.filter { it.tier == tier }
            if (models.isEmpty()) return@forEach
            item {
                EtaPreferenceGroupTitle(tier.label)
            }
            item {
                EtaPreferenceGroup {
                    models.forEachIndexed { index, model ->
                        if (index > 0) EtaPreferenceDivider()
                        MarketModelRow(
                            model = model,
                            status = status[model.id],
                            downloaded = model.id in downloadedIds,
                            onDownload = { startDownload(model) },
                            onCancel = { cancelDownload(model) },
                            onShowDetail = { detailModel = model },
                        )
                    }
                }
            }
        }

        // ── 生图模型：与语言模型并列的独立分区 ────────────────────────
        // 为什么单列一区：生图权重不是 GGUF、不走下载、也不能和 LLM 同时驻留，
        // 混进「轻量/主力/高阶」只会让人以为它是又一个可以随便切换的语言模型。
        if (ImageGenCatalog.MODELS.isNotEmpty()) {
            item { EtaPreferenceGroupTitle("生图模型 · 端侧 NPU") }
            item {
                EtaPreferenceGroup {
                    ImageGenCatalog.MODELS.forEachIndexed { index, model ->
                        if (index > 0) EtaPreferenceDivider()
                        ImageModelRow(
                            model = model,
                            files = imageFiles[model.id].orEmpty(),
                            batch = assetStates[ImageGenCatalog.batchKey(model.id)],
                            onDownload = { startImageDownload(model, includeOptional = false) },
                            onCancel = { cancelImageDownload(model, includeOptional = false) },
                            onShowDetail = { detailImageModel = model },
                        )
                        // 超分件单独一行：105MB 的可选件不该混进 2GB 主语权重的进度里。
                        val upscaler = imageFiles[model.id].orEmpty().firstOrNull { it.file.optional }
                        if (upscaler != null) {
                            EtaPreferenceDivider()
                            UpscalerRow(
                                model = model,
                                state = upscaler,
                                batch = assetStates[ImageGenCatalog.upscalerBatchKey(model.id)],
                                onDownload = { startImageDownload(model, includeOptional = true) },
                                onCancel = { cancelImageDownload(model, includeOptional = true) },
                            )
                        }
                    }
                }
            }
        }

        // ── 页脚：空间与去向（合并成一行，别再单独占一个分区）─────────
        item {
            EtaPreferenceGroupTitle("存储与去向")
        }
        item {
            EtaPreferenceGroup {
                EtaArrowPreference(
                    title = "可用空间 ${fmtSize(freeMb)}",
                    summary = "存于应用私有目录（f2fs），系统下载器后台续传",
                    startAction = {
                        EtaPreferenceIcon(glyph = XuanGlyphType.Model, tint = EtaPreferenceColors.Blue)
                    },
                    onClick = { scope.launch { refresh() } },
                )
                EtaPreferenceDivider()
                EtaArrowPreference(
                    title = "去「本地模型」页设为主模型并加载",
                    summary = "市场页只管下载；加载与运行参数在本地模型页配置",
                    startAction = {
                        EtaPreferenceIcon(glyph = XuanGlyphType.Model, tint = EtaPreferenceColors.Green)
                    },
                    onClick = onOpenLocalModels,
                )
                if (message.isNotBlank()) {
                    EtaPreferenceDivider()
                    Text(
                        text = message,
                        style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                    )
                }
            }
        }

        item {
            Text(
                text = "共 ${LocalModelCatalog.MODELS.size} 个语言模型、" +
                    "${ImageGenCatalog.MODELS.size} 个生图模型。语言模型权重来自各自官方仓库，" +
                    "本应用只提供下载链接；生图模型为端侧转换的 QNN context，权重托管在本项目的" +
                    " GitHub Release（${ImageGenCatalog.ASSET_TAG}），下载自动测速、断点续传并校验 SHA-256，" +
                    "长按条目可查看文件体检详情。",
                style = MiuixTheme.textStyles.footnote1,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            )
        }
    }

    detailImageModel?.let { model ->
        val states = imageFiles[model.id].orEmpty()
        ItemDescriptionDialog(
            title = model.title,
            description = buildString {
                append(model.tagline).append("\n\n")
                append(model.summary).append("\n\n")
                append("分辨率 ").append(model.resolution).append("×").append(model.resolution)
                append(" · fp16 · ").append(model.backend).append("\n")
                append("合计 ").append(fmtSize(model.sizeMb))
                append(" · UNet 单步 ").append("%.1f".format(model.stepSeconds)).append("s\n\n")
                append("文件体检\n")
                states.forEach { s ->
                    append("· ").append(s.file.name).append("（").append(s.file.role).append("）")
                    if (s.complete) {
                        append("已就位 ").append(fmtSize(s.bytes / 1024 / 1024))
                    } else if (s.bytes > 0) {
                        append("体积不足 ").append(fmtSize(s.bytes / 1024 / 1024))
                        append(" / 应 ").append(fmtSize(s.file.sizeMb))
                    } else if (s.file.optional) {
                        append("未装（可选，装了才能出 1024/2048）")
                    } else {
                        append("缺失（应 ").append(fmtSize(s.file.sizeMb)).append("）")
                    }
                    append("\n")
                }
                append("\n目录 ").append(ImageGenCatalog.dir(appContext).absolutePath)
            },
            onDismiss = { detailImageModel = null },
        )
    }

    detailModel?.let { model ->
        ItemDescriptionDialog(
            title = model.title,
            description = "${model.tagline}\n\n${model.summary}\n\n" +
                "体积 ${fmtSize(model.totalSizeMb)} · 建议可用内存约 ${needMemGb(model)}GB",
            onDismiss = { detailModel = null },
        )
    }
}

/**
 * 主推模型卡：市场页唯一的强调卡。
 *
 * 信息层级：徽标 → 名称 → 一行标语 → 三项硬指标 → 操作。指标用等宽小字分列，
 * 不再写成一句话，避免又变成"说明抢眼"。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun RecommendedModelCard(
    model: LocalCatalogModel,
    status: ModelDownloadStatus?,
    downloaded: Boolean,
    onDownload: () -> Unit,
    onCancel: () -> Unit,
    onOpenLocalModels: () -> Unit,
    onShowDetail: () -> Unit,
) {
    val active = status.isActive()
    EtaCard(
        modifier = Modifier
            .padding(horizontal = EtaPreferenceDefaults.SidePadding)
            .padding(bottom = EtaPreferenceDefaults.GroupSpacing),
        insideMargin = PaddingValues(XuanSpace.lg),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .background(XuanColors.xuanViolet, XuanShape.seal)
                    .padding(horizontal = 6.dp, vertical = 2.dp),
            ) {
                Text(
                    text = "推荐",
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onPrimary,
                    fontWeight = FontWeight.Medium,
                )
            }
            Spacer(Modifier.width(8.dp))
            Text(
                text = "端侧 Agent 首选",
                style = MiuixTheme.textStyles.footnote1,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
            Spacer(Modifier.weight(1f))
            Text(
                text = "详情",
                style = MiuixTheme.textStyles.footnote1,
                color = XuanColors.xuanViolet,
                modifier = Modifier
                    .combinedClickable(onClick = onShowDetail)
                    .padding(vertical = 4.dp),
            )
        }
        Spacer(Modifier.height(10.dp))
        Text(
            text = model.title,
            style = MiuixTheme.textStyles.title3,
            fontWeight = FontWeight.SemiBold,
            color = MiuixTheme.colorScheme.onSurfaceContainer,
        )
        Spacer(Modifier.height(4.dp))
        Text(
            text = model.tagline,
            style = MiuixTheme.textStyles.body2,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        )
        Spacer(Modifier.height(12.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(XuanSpace.lg)) {
            Metric("体积", fmtSize(model.totalSizeMb))
            Metric("实测速度", "17.4 t/s")
            Metric("上下文", "1M")
        }
        Spacer(Modifier.height(14.dp))
        when {
            active -> {
                status?.let { DownloadProgress(it) }
                Spacer(Modifier.height(8.dp))
                EtaTextButton(
                    text = "取消下载",
                    onClick = onCancel,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            downloaded -> EtaTextButton(
                text = "已下载 · 去本地模型页加载",
                onClick = onOpenLocalModels,
                modifier = Modifier.fillMaxWidth(),
            )
            else -> EtaTextButton(
                text = if (status?.state == DownloadState.FAILED) "重新下载" else "下载（${fmtSize(model.totalSizeMb)}）",
                onClick = onDownload,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun Metric(label: String, value: String) {
    Column {
        Text(
            text = value,
            style = MiuixTheme.textStyles.body1,
            fontWeight = FontWeight.Medium,
            color = MiuixTheme.colorScheme.onSurfaceContainer,
        )
        Text(
            text = label,
            style = MiuixTheme.textStyles.footnote1,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        )
    }
}

/** 细进度条：手绘两根线，避免为一条进度条引入额外控件依赖。 */
@Composable
private fun DownloadProgress(status: ModelDownloadStatus) {
    val fraction = status.progress.coerceIn(0f, 1f)
    Column {
        Text(
            text = "下载中 ${(fraction * 100).toInt()}%　" +
                "${fmtSize(status.downloadedBytes / 1024 / 1024)} / ${fmtSize(status.totalBytes / 1024 / 1024)}",
            style = MiuixTheme.textStyles.footnote1,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        )
        Spacer(Modifier.height(6.dp))
        DownloadBar(fraction)
    }
}

/** 只画进度条本体（列表行内用，文字已在副标题里）。 */
@Composable
private fun DownloadBar(fraction: Float) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(PROGRESS_TRACK_HEIGHT)
            .background(XuanColors.inkLineSoft, RoundedCornerShape(percent = 50)),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth(fraction.coerceIn(0f, 1f))
                .height(PROGRESS_TRACK_HEIGHT)
                .background(XuanColors.xuanViolet, RoundedCornerShape(percent = 50)),
        )
    }
}

/**
 * 列表行：名称 + 一行标语 + 体积，右侧是状态动作。
 *
 * 点击 = 下载 / 取消；长按 = 完整说明。行内**不再显示整段介绍**——
 * 那是上一版"说明比模型还抢眼"的直接原因。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MarketModelRow(
    model: LocalCatalogModel,
    status: ModelDownloadStatus?,
    downloaded: Boolean,
    onDownload: () -> Unit,
    onCancel: () -> Unit,
    onShowDetail: () -> Unit,
) {
    val active = status.isActive()
    val suffix = when {
        active -> "取消"
        downloaded -> "已下载"
        status?.state == DownloadState.FAILED -> "重试"
        else -> "下载"
    }
    EtaPreferenceRow(
        title = null,
        interaction = Modifier.combinedClickable(
            onClick = if (active) onCancel else onDownload,
            onLongClick = onShowDetail,
        ),
        startAction = {
            EtaPreferenceIcon(
                glyph = if (downloaded) XuanGlyphType.Model else XuanGlyphType.Download,
                tint = when {
                    active -> EtaPreferenceColors.Blue
                    downloaded -> EtaPreferenceColors.Green
                    else -> EtaPreferenceColors.Blue
                },
            )
        },
        endActions = {
            Text(
                text = suffix,
                style = MiuixTheme.textStyles.body2,
                color = if (active) XuanColors.cinnabar else MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
        },
        // 下载中：行内直接给一条进度条，不用进详情或等通知栏。
        bottomAction = if (active) {
            {
                Spacer(Modifier.height(6.dp))
                status?.let { DownloadBar(it.progress) }
            }
        } else null,
        titleContent = {
            Text(
                text = model.title,
                style = MiuixTheme.textStyles.body1,
                fontWeight = FontWeight.Medium,
                color = MiuixTheme.colorScheme.onSurfaceContainer,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val second = when {
                active -> status?.let {
                    "下载中 ${(it.progress * 100).toInt()}% · " +
                        fmtSize(it.downloadedBytes / 1024 / 1024) + " / ${fmtSize(it.totalBytes / 1024 / 1024)}"
                } ?: "下载中"
                status?.state == DownloadState.FAILED -> "下载失败（code=${status.reason}）"
                downloaded -> "${fmtSize(model.totalSizeMb)} · 已在本机"
                model.multimodal -> "${fmtSize(model.totalSizeMb)}（含视觉塔） · ${model.tagline}"
                else -> "${fmtSize(model.totalSizeMb)} · ${model.tagline}"
            }
            Text(
                text = second,
                style = MiuixTheme.textStyles.body2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
    )
}

/**
 * 生图模型行（主权重）：点按 = 下载 / 暂停，长按 = 体检详情。
 *
 * 只负责必装三件套（unet + TE + VAE）。超分是可选件，单独一行，见 [UpscalerRow]。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ImageModelRow(
    model: ImageGenModel,
    files: List<ImageGenFileState>,
    batch: AssetBatchState?,
    onDownload: () -> Unit,
    onCancel: () -> Unit,
    onShowDetail: () -> Unit,
) {
    val requiredFiles = files.filterNot { it.file.optional }
    val active = batch?.active == true
    val installed = requiredFiles.isNotEmpty() && requiredFiles.all { it.complete }
    val present = requiredFiles.count { it.bytes > 0 }
    val required = requiredFiles.size
    EtaPreferenceRow(
        title = null,
        interaction = Modifier.combinedClickable(
            onClick = if (active) onCancel else onDownload,
            onLongClick = onShowDetail,
        ),
        startAction = {
            EtaPreferenceIcon(
                glyph = if (installed) XuanGlyphType.Image else XuanGlyphType.Download,
                tint = if (installed) EtaPreferenceColors.Green else EtaPreferenceColors.Blue,
            )
        },
        endActions = {
            Text(
                text = when {
                    active -> "暂停"
                    batch?.status == AssetStatus.FAILED -> "重试"
                    batch?.status == AssetStatus.CANCELLED -> "续传"
                    installed -> "已就位"
                    else -> "下载"
                },
                style = MiuixTheme.textStyles.body2,
                color = when {
                    active -> XuanColors.cinnabar
                    installed -> EtaPreferenceColors.Green
                    else -> MiuixTheme.colorScheme.onSurfaceVariantSummary
                },
            )
        },
        bottomAction = if (active) {
            {
                Spacer(Modifier.height(6.dp))
                DownloadBar(batch?.progress ?: 0f)
            }
        } else null,
        titleContent = {
            Text(
                text = model.title,
                style = MiuixTheme.textStyles.body1,
                fontWeight = FontWeight.Medium,
                color = MiuixTheme.colorScheme.onSurfaceContainer,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val second = when {
                active && batch != null -> buildString {
                    append("下载中 ").append((batch.progress * 100).toInt()).append("% · ")
                    append(batch.fileIndex).append('/').append(batch.fileCount).append(' ')
                    append(batch.fileName).append(" · ")
                    append(fmtSize(batch.downloadedBytes / 1024 / 1024)).append(" / ")
                    append(fmtSize(batch.totalBytes / 1024 / 1024))
                    if (batch.mirror.isNotBlank()) append(" · ").append(batch.mirror)
                }
                batch?.status == AssetStatus.FAILED -> "下载失败：${batch.message}"
                installed -> "${fmtSize(model.sizeMb)} · ${model.resolution}² · DPM++ 2M"
                batch?.status == AssetStatus.CANCELLED ->
                    "已暂停 ${fmtSize(batch.downloadedBytes / 1024 / 1024)} / " +
                        "${fmtSize(batch.totalBytes / 1024 / 1024)} · 点按续传"
                else -> "${fmtSize(model.sizeMb)} · $present/$required 个文件已就位 · 点按下载"
            }
            Text(
                text = second,
                style = MiuixTheme.textStyles.body2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
    )
}

/**
 * 超分件单独一行：可选、体积小、有独立进度。
 *
 * 为什么拆出来：主权重 2GB 与 105MB 的超分混在一个批次里，用户想只要 512 出图时
 * 没法跳过超分；分开之后「先跑起来」和「补超分」是两次独立决定。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun UpscalerRow(
    model: ImageGenModel,
    state: ImageGenFileState,
    batch: AssetBatchState?,
    onDownload: () -> Unit,
    onCancel: () -> Unit,
) {
    val active = batch?.active == true
    EtaPreferenceRow(
        title = null,
        interaction = Modifier.combinedClickable(onClick = if (active) onCancel else onDownload),
        startAction = {
            EtaPreferenceIcon(
                glyph = if (state.complete) XuanGlyphType.Image else XuanGlyphType.Download,
                tint = if (state.complete) EtaPreferenceColors.Green else EtaPreferenceColors.Blue,
            )
        },
        endActions = {
            Text(
                text = when {
                    active -> "暂停"
                    batch?.status == AssetStatus.FAILED -> "重试"
                    batch?.status == AssetStatus.CANCELLED -> "续传"
                    state.complete -> "已安装"
                    else -> "下载"
                },
                style = MiuixTheme.textStyles.body2,
                color = when {
                    active -> XuanColors.cinnabar
                    state.complete -> EtaPreferenceColors.Green
                    else -> MiuixTheme.colorScheme.onSurfaceVariantSummary
                },
            )
        },
        bottomAction = if (active) {
            {
                Spacer(Modifier.height(6.dp))
                DownloadBar(batch?.progress ?: 0f)
            }
        } else null,
        titleContent = {
            Text(
                text = "Real-ESRGAN x4 超分",
                style = MiuixTheme.textStyles.body1,
                fontWeight = FontWeight.Medium,
                color = MiuixTheme.colorScheme.onSurfaceContainer,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = when {
                    active && batch != null -> "下载中 " +
                        "${(batch.progress * 100).toInt()}% · " +
                        fmtSize(batch.downloadedBytes / 1024 / 1024) + " / " +
                        fmtSize(batch.totalBytes / 1024 / 1024) +
                        (batch.mirror.takeIf { it.isNotBlank() }?.let { " · $it" } ?: "")
                    batch?.status == AssetStatus.FAILED -> "下载失败：${batch.message}"
                    state.complete -> "${fmtSize(state.file.sizeMb)} · 已安装，可出 1024 / 2048"
                    else -> "可选 · ${fmtSize(state.file.sizeMb)} · 装了才能出 1024 / 2048"
                },
                style = MiuixTheme.textStyles.body2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
    )
}

private fun ModelDownloadStatus?.isActive(): Boolean =
    this != null && (
        state == DownloadState.RUNNING ||
            state == DownloadState.PENDING ||
            state == DownloadState.PAUSED
        )

/** 体积显示：≥1024MB 用 GB，避免出现 "2382MB" 这种不直观的数。 */
private fun fmtSize(mb: Long): String =
    if (mb >= 1024) String.format("%.2f GB", mb / 1024.0) else "$mb MB"

/**
 * 可用内存需求估算：权重 + KV/运行时余量。
 * 系数来自实测（4B ≈ 4GB、8B ≈ 6GB，见 README「我的手机能跑吗」），
 * 仅用于给用户一个量级提示，实际由应用内的内存预检把关。
 */
private fun needMemGb(model: LocalCatalogModel): String =
    String.format("%.1f", (model.totalSizeMb / 1024.0) + 1.5)
