package cn.yangrq.weixuan.ui

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import cn.yangrq.weixuan.local.AssetDownloads
import cn.yangrq.weixuan.local.AssetSpec
import cn.yangrq.weixuan.local.AssetStatus
import cn.yangrq.weixuan.ui.components.EtaTextButton
import cn.yangrq.weixuan.ui.components.EtaWindowDialog
import cn.yangrq.weixuan.ui.design.XuanColors
import cn.yangrq.weixuan.updater.AppUpdater
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** 更新对话框的阶段。 */
private enum class UpdatePhase { IDLE, CHECKING, LATEST, AVAILABLE, DOWNLOADING, READY, ERROR }

private const val UPDATE_BATCH_KEY = "app:update"

/**
 * 版本更新对话框。
 *
 * 打开即自动查一次（GitHub API 在国内偶有抖动，失败只显示原因，不阻塞其他功能）；
 * 下载走 [AssetDownloads]，因此同样具备「镜像测速 + 断点续传 + SHA-256 校验」。
 * 装包交给系统安装器，应用本身不申请静默安装。
 */
@Composable
internal fun AppUpdateDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val batchStates by AssetDownloads.states.collectAsState()
    val batch = batchStates[UPDATE_BATCH_KEY]

    val installed = remember { AppUpdater.installedVersion(context) }
    var phase by remember { mutableStateOf(UpdatePhase.IDLE) }
    var release by remember { mutableStateOf<AppUpdater.ReleaseInfo?>(null) }
    var error by remember { mutableStateOf("") }
    var sha by remember { mutableStateOf("") }

    fun check() {
        if (phase == UpdatePhase.CHECKING || phase == UpdatePhase.DOWNLOADING) return
        phase = UpdatePhase.CHECKING
        error = ""
        scope.launch {
            AppUpdater.check(context).fold(
                onSuccess = { info ->
                    release = info
                    phase = if (info == null) UpdatePhase.LATEST else UpdatePhase.AVAILABLE
                },
                onFailure = {
                    error = it.message ?: it::class.java.simpleName
                    phase = UpdatePhase.ERROR
                },
            )
        }
    }

    LaunchedEffect(Unit) { check() }

    // 批次结束后把阶段推到位：下完 → 可安装；失败 → 显示原因。
    LaunchedEffect(batch?.status) {
        when (batch?.status) {
            AssetStatus.DONE -> {
                val info = release ?: return@LaunchedEffect
                val apk = java.io.File(AppUpdater.updateDir(context), info.apkName)
                if (apk.isFile) phase = UpdatePhase.READY else {
                    error = "下载完成但文件不存在"
                    phase = UpdatePhase.ERROR
                }
            }
            AssetStatus.FAILED -> {
                error = batch?.message.orEmpty()
                phase = UpdatePhase.ERROR
            }
            else -> Unit
        }
    }

    fun download() {
        val info = release ?: return
        phase = UpdatePhase.DOWNLOADING
        error = ""
        scope.launch {
            // 有 .sha256 资产就顺手取来校验；取不到就只按体积校验。
            sha = info.shaUrl?.let { AppUpdater.fetchSha(it) }.orEmpty()
            val target = java.io.File(AppUpdater.updateDir(context), info.apkName)
            AssetDownloads.start(
                key = UPDATE_BATCH_KEY,
                label = "微玄 ${info.version}",
                specs = listOf(
                    AssetSpec(
                        name = info.apkName,
                        url = info.apkUrl,
                        bytes = info.apkBytes,
                        sha256 = sha,
                        target = target,
                    ),
                ),
            )
        }
    }

    fun install() {
        val info = release ?: return
        val apk = java.io.File(AppUpdater.updateDir(context), info.apkName)
        AppUpdater.install(context, apk).onFailure {
            error = "无法拉起安装器：${it.message ?: it::class.java.simpleName}"
            phase = UpdatePhase.ERROR
        }
    }

    EtaWindowDialog(
        show = true,
        title = "检查更新",
        summary = "当前版本 v$installed",
        onDismissRequest = onDismiss,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            val info = release
            when (phase) {
                UpdatePhase.IDLE, UpdatePhase.CHECKING -> Text(
                    text = "正在向 GitHub 查询最新版本…",
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
                UpdatePhase.LATEST -> Text(
                    text = "已是最新版本 v$installed。",
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
                UpdatePhase.AVAILABLE -> {
                    Text(
                        text = "发现新版本 v${info?.version.orEmpty()}" +
                            "（${info?.apkBytes?.div(1024 * 1024) ?: 0} MB）",
                        style = MiuixTheme.textStyles.body1,
                        color = MiuixTheme.colorScheme.onSurfaceContainer,
                    )
                    if (!info?.notes.isNullOrBlank()) {
                        Text(
                            text = AppUpdater.summarizeNotes(info!!.notes),
                            style = MiuixTheme.textStyles.body2,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            modifier = Modifier.fillMaxWidth().heightIn(max = 260.dp)
                                .verticalScroll(rememberScrollState()),
                        )
                    }
                }
                UpdatePhase.DOWNLOADING -> {
                    val fraction = batch?.progress ?: 0f
                    Text(
                        text = "下载中 ${(fraction * 100).toInt()}% · " +
                            fmtMb(batch?.downloadedBytes ?: 0) + " / " +
                            fmtMb(batch?.totalBytes ?: 0) +
                            (batch?.mirror?.takeIf { it.isNotBlank() }?.let { " · $it" } ?: ""),
                        style = MiuixTheme.textStyles.body2,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                    ThinBar(fraction)
                    Text(
                        text = "支持断点续传：中途退出或断网后，再次点「继续下载」会从已下载的位置接着来。",
                        style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                }
                UpdatePhase.READY -> Text(
                    text = "v${info?.version.orEmpty()} 已下载并校验完成，点击「安装」交给系统安装器。",
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
                UpdatePhase.ERROR -> Text(
                    text = "更新检查失败：$error",
                    style = MiuixTheme.textStyles.body2,
                    color = XuanColors.cinnabar,
                )
            }

            Spacer(Modifier.height(4.dp))

            when (phase) {
                UpdatePhase.AVAILABLE -> {
                    EtaTextButton(
                        text = "下载更新",
                        onClick = ::download,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    EtaTextButton(
                        text = "在浏览器中打开 Release",
                        onClick = {
                            context.startActivity(
                                Intent(Intent.ACTION_VIEW, Uri.parse(AppUpdater.RELEASES_URL)),
                            )
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                UpdatePhase.DOWNLOADING -> {
                    EtaTextButton(
                        text = "暂停下载",
                        onClick = { AssetDownloads.cancel(UPDATE_BATCH_KEY) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                UpdatePhase.READY -> EtaTextButton(
                    text = "安装",
                    onClick = ::install,
                    modifier = Modifier.fillMaxWidth(),
                )
                UpdatePhase.CHECKING -> Unit
                else -> EtaTextButton(
                    text = if (phase == UpdatePhase.ERROR) "重试" else "重新检查",
                    onClick = ::check,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            if (phase == UpdatePhase.ERROR || phase == UpdatePhase.DOWNLOADING) {
                // 暂停后允许原地续传，不必重新检查。
                if (batch?.status == AssetStatus.CANCELLED) {
                    EtaTextButton(
                        text = "继续下载",
                        onClick = ::download,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
            EtaTextButton(
                text = "关闭",
                onClick = onDismiss,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun ThinBar(fraction: Float) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(3.dp)
            .background(XuanColors.inkLineSoft, RoundedCornerShape(percent = 50)),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth(fraction.coerceIn(0f, 1f))
                .height(3.dp)
                .background(XuanColors.xuanViolet, RoundedCornerShape(percent = 50)),
        )
    }
}

private fun fmtMb(bytes: Long): String =
    if (bytes >= 1024L * 1024 * 1024) String.format("%.2f GB", bytes / 1024.0 / 1024 / 1024) else
        "${bytes / 1024 / 1024} MB"
