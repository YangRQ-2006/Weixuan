package cn.yangrq.weixuan.ui

import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import cn.yangrq.weixuan.local.LocalSettings
import cn.yangrq.weixuan.ui.components.EtaOverlayDropdownPreference
import cn.yangrq.weixuan.ui.components.EtaPreferenceDivider
import cn.yangrq.weixuan.ui.components.EtaPreferenceGroup
import cn.yangrq.weixuan.ui.components.EtaPreferenceGroupTitle
import cn.yangrq.weixuan.ui.components.MiuixScaffoldPage
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 生图二级设置页（2026-12-03）。
 *
 * 只放**默认值**：助手调用 generate_image 时若没显式指定参数，就套用这里的清晰度与比例；
 * 用户在对话里说「要 2048」「竖屏壁纸」时模型仍可单次覆盖。
 *
 * 清晰度走「超分」而不是重转 UNet：NPU 的 UNet/VAE context 是固定 512² 的，
 * 512 原生出图后由 Real-ESRGAN x4 补到 2048²，再按比例居中裁切。
 */
@Composable
internal fun ImageGenSettingsScreen(onBack: () -> Unit) {
    val upscaleLabels = listOf("512² · 最快", "1024² · 推荐", "2048² · 最清晰")
    val upscaleValues = listOf(1, 2, 4)
    val ratioLabels = LocalSettings.SUPPORTED_IMAGE_RATIOS

    var upscale by remember { mutableIntStateOf(LocalSettings.imageUpscale) }
    var ratio by remember { mutableStateOf(LocalSettings.imageRatio) }

    MiuixScaffoldPage(title = "生图", onBack = onBack) {
        item(key = "image_gen_quality_title") {
            EtaPreferenceGroupTitle(text = "出图")
        }
        item(key = "image_gen_quality_card") {
            EtaPreferenceGroup(modifier = Modifier.padding(horizontal = 16.dp).padding(bottom = 16.dp)) {
                EtaOverlayDropdownPreference(
                    title = "清晰度",
                    summary = upscaleLabels[upscaleValues.indexOf(upscale).coerceAtLeast(0)],
                    items = upscaleLabels,
                    selectedIndex = upscaleValues.indexOf(upscale).coerceAtLeast(0),
                    onSelectedIndexChange = { index ->
                        upscaleValues.getOrNull(index)?.let { value ->
                            upscale = value
                            LocalSettings.imageUpscale = value
                        }
                    },
                )
                EtaPreferenceDivider(hasLeading = false)
                EtaOverlayDropdownPreference(
                    title = "图片比例",
                    summary = ratio,
                    items = ratioLabels,
                    selectedIndex = ratioLabels.indexOf(ratio).coerceAtLeast(0),
                    onSelectedIndexChange = { index ->
                        ratioLabels.getOrNull(index)?.let { value ->
                            ratio = value
                            LocalSettings.imageRatio = value
                        }
                    },
                )
            }
        }

        item(key = "image_gen_note") {
            EtaPreferenceGroupTitle(text = "说明")
        }
        item(key = "image_gen_note_card") {
            EtaPreferenceGroup(modifier = Modifier.padding(horizontal = 16.dp).padding(bottom = 16.dp)) {
                Text(
                    text = "清晰度靠出图后的 Real-ESRGAN x4 超分实现，不改变构图；" +
                        "比例是超分后居中裁切，例如 16:9 会从 2048² 里裁出 2048×1152。\n\n" +
                        "缺 esrgan.bin 时会自动退回 512²，不会失败。",
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                )
            }
        }

        item(key = "image_gen_model_title") {
            EtaPreferenceGroupTitle(text = "模型")
        }
        item(key = "image_gen_model_card") {
            EtaPreferenceGroup(modifier = Modifier.padding(horizontal = 16.dp).padding(bottom = 24.dp)) {
                Text(
                    text = "DreamShaper 8 · SD1.5 架构 · Hexagon NPU fp16\n" +
                        "DPM++ 2M 采样，512² 热态约 16 秒，超分后 1024²/2048²。\n" +
                        "模型文件在 模型市场 → 生图模型 里可直接查看体积与体检结果。",
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                )
            }
        }
    }
}
