package cn.yangrq.weixuan.local

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * 本地图像生成引擎（高通 Hexagon NPU / QNN HTP 后端）。
 *
 * 与 [ImageGenerationEngine]（GPU + stable-diffusion.cpp）并存，出图流程完全在本机：
 *   CLIP 文本编码（te2_16）→ UNet 20 步 CFG 去噪（unet_f16p）→ VAE 解码（vae16）
 * 三个 context 由 qairt-context-binary-generator 预编译，单次加载常驻约 2.1GB。
 *
 * 实测（骁龙 8 Elite Gen 5 / SM8850 / HTP v81）：UNet 单步（cond+uncond 各一次图执行）
 * 约 1.1s，20 步约 22s，VAE 解码 0.9s，单张 512² 合计 24.9s（不含 2.1GB 权重的首次加载）。
 *
 * ## 内存仲裁
 * 与 GPU 路线相同：NPU 路线也要停 LLM 服务才能腾出 2.1GB。见 [ImageGenerationEngine.prepare]。
 *
 * ## 线程
 * QNN 上下文非线程安全，所有 native 调用串行在调用线程上执行。
 */
class NpuImageEngine(private val context: Context) {

    companion object {
        private const val TAG = "WeiXuanNPU"

        /** NPU 权重目录：<外部 App 专属目录>/models/sd/npu/ */
        fun modelDir(context: Context): File =
            File(ImageGenerationEngine.modelDir(context), "npu")

        /** 运行时辅助文件目录（skel 与 .cat，首次启动从 assets 释放） */
        fun runtimeDir(context: Context): File = File(context.filesDir, "npu_lib")

        private const val FILE_TE = "text_encoder.bin"
        private const val FILE_UNET = "unet.bin"
        private const val FILE_VAE = "vae.bin"
        private const val FILE_ESR = "esrgan.bin"

        /** 三件套是否齐全（App 用来决定是否把 npu 作为可用后端） */
        fun isAvailable(context: Context): Boolean {
            val d = modelDir(context)
            return File(d, FILE_TE).length() > 0 &&
                File(d, FILE_UNET).length() > 0 &&
                File(d, FILE_VAE).length() > 0
        }

        /** 超分模型是否在位（决定能否出 1024 / 2048 的图）。 */
        fun hasUpscaler(context: Context): Boolean =
            File(modelDir(context), FILE_ESR).length() > 0
    }

    enum class State { IDLE, PREPARING, READY, GENERATING }

    @Volatile
    var state: State = State.IDLE
        private set

    @Volatile
    var llmWasRunning: Boolean = false
        private set

    /** 出图进度回调（已完成的 UNet 次数 / 总次数） */
    @Volatile
    var onProgress: ((Int, Int) -> Unit)? = null

    // ---- 准备 ---------------------------------------------------------------

    /**
     * 释放 assets 里的 .cat，返回其目录（拼进 ADSP_LIBRARY_PATH 的第二个搜索路径）。
     *
     * skel（libQnnHtpV81Skel.so）走 jniLibs，安装后就在 nativeLibraryDir 里；
     * .cat 无法随 .so 一起打包到 nativeLibraryDir，只能放到应用私有目录。
     * 这两个文件都必须在 ADSP_LIBRARY_PATH 里，缺一个就是 Transport layer setup failed。
     */
    private fun ensureRuntimeFiles(): File {
        val dir = runtimeDir(context).also { it.mkdirs() }
        val dst = File(dir, "libqnnhtpv81.cat")
        if (dst.length() <= 0) {
            context.assets.open("npu/libqnnhtpv81.cat").use { input ->
                dst.outputStream().use { out -> input.copyTo(out) }
            }
            Log.i(TAG, "释放 libqnnhtpv81.cat -> ${dst.absolutePath}")
        }
        return dir
    }

    /** @return 成功 null；失败为中文原因 */
    suspend fun prepare(): String? {
        if (state != State.IDLE && state != State.READY) return "引擎正忙（$state）"

        state = State.PREPARING
        try {
            llmWasRunning = LlamaServerProcess.isRunning()
            if (llmWasRunning) {
                Log.i(TAG, "出图前停止 LLM 服务（内存仲裁）")
                LlamaServerProcess.stop()
                repeat(40) {
                    if (!LlamaServerProcess.isRunning()) return@repeat
                    kotlinx.coroutines.delay(100)
                }
                if (LlamaServerProcess.isRunning()) {
                    state = State.IDLE
                    return "LLM 服务停止失败，内存不足"
                }
            }

            // 温度门控（2026-12-03 修正）：不能用 /sys/class/thermal 的全温区峰值。
            // 实测该读数在 App 冷启动/安装 dexopt 时单体核心会瞬时冲到 78~89℃，而同一时刻
            // 机身与电池都是凉的、其余核心 45℃ —— 拿这个峰值当"结温"会误杀正常出图
            // （用户已两次指出"我摸手机是冰凉的，你量错了"）。
            // 改用电池温度（贴机体感、不随单核 boost 跳变）+ 平台热状态做门控；
            // 核心峰值只记 warn 日志，不拦截。
            kotlinx.coroutines.delay(800)
            val guard = LocalResourceGuard()
            val peak = runCatching { guard.maxTemperatureC() }.getOrDefault(0f)
            val battery = runCatching { guard.batteryTempC(context) }.getOrDefault(0)
            val thermal = runCatching { guard.thermalStatus(context) }.getOrDefault(0)
            Log.i(TAG, "温度检查：电池 ${battery}°C / 核心峰值 ${"%.1f".format(peak)}°C / 热状态 $thermal")
            // 电池 >45℃ 是真·机身过热；热状态仅作参考（MIUI 常年虚报 SEVERE，不单独拦截）
            if (battery > 45 && thermal >= android.os.PowerManager.THERMAL_STATUS_SEVERE) {
                state = State.IDLE
                return "机身温度 ${battery}°C 已过热，已拒绝出图（可稍后再试）"
            }
            if (battery > 42 || peak > LocalResourceGuard.TEMP_CRITICAL) {
                Log.w(TAG, "温度偏高（电池 ${battery}°C / 峰值 ${"%.1f".format(peak)}°C），仍继续（NPU 负载远低于 GPU）")
            }

            val dir = modelDir(context)
            if (!isAvailable(context)) {
                state = State.IDLE
                return "NPU 模型不完整，需要 ${dir.absolutePath} 下的 " +
                    "unet.bin / text_encoder.bin / vae.bin"
            }

            val adspDir = ensureRuntimeFiles().absolutePath
            val libDir = context.applicationInfo.nativeLibraryDir
            if (!QnnRunner.open(libDir, adspDir, dir.absolutePath)) {
                state = State.IDLE
                return "QNN 初始化失败：${QnnRunner.lastError}"
            }

            state = State.READY
            Log.i(TAG, "NPU 引擎就绪（LLM 曾运行=$llmWasRunning）")
            return null
        } catch (t: Throwable) {
            state = State.IDLE
            Log.e(TAG, "prepare 异常", t)
            return "NPU 准备异常：${t.message}"
        }
    }

    // ---- 生成 ---------------------------------------------------------------

    /**
     * 文生图（固定 512×512 出图，SD1.5 的 latent 是 64×64）。
     *
     * @param upscale 输出倍率：1 = 原生 512；2 = 超分到 1024；4 = 超分到 2048。
     *   2/4 需要 `esrgan.bin`（Real-ESRGAN x4）在位，缺省时自动退回 512 并记一条警告——
     *   宁可给 512 也不让整次出图失败。
     * @return PNG 字节；失败 null（原因见日志 tag WeiXuanNPU）
     */
    fun generate(
        cfg: ImageGenerationEngine.GenConfig,
        upscale: Int = 1,
        ratio: String = "1:1",
    ): ByteArray? {
        if (state != State.READY) {
            Log.e(TAG, "generate: 状态=$state，未就绪")
            return null
        }
        state = State.GENERATING
        try {
            return doGenerate(cfg, upscale, ratio)
        } catch (t: Throwable) {
            Log.e(TAG, "generate 异常", t)
            return null
        } finally {
            state = State.READY
        }
    }

    private fun doGenerate(
        cfg: ImageGenerationEngine.GenConfig,
        upscale: Int,
        ratio: String,
    ): ByteArray? {
        val steps = cfg.steps.coerceIn(4, 50)
        val scale = cfg.cfgScale.coerceIn(1f, 20f)
        val seed = if (cfg.seed >= 0) cfg.seed else Random.nextLong(0, Long.MAX_VALUE)

        // ① 文本编码：条件 + 无条件
        val tok = ClipTokenizer.get(context)
        val encC = FloatArray(QnnRunner.ENC_DIM)
        val encU = FloatArray(QnnRunner.ENC_DIM)
        if (!QnnRunner.runTe(tok.encode(cfg.prompt), encC)) {
            Log.e(TAG, "TE(cond) 失败：${QnnRunner.lastError}")
            return null
        }
        if (!QnnRunner.runTe(tok.encode(cfg.negativePrompt ?: ""), encU)) {
            Log.e(TAG, "TE(uncond) 失败：${QnnRunner.lastError}")
            return null
        }

        // ② 初始噪声：N(0,1) × sqrt(1-ā_999)，SD1.5 的 init_noise_sigma ≈ 1.0
        val rnd = java.util.Random(seed)
        val x = FloatArray(QnnRunner.LATENT)
        for (i in x.indices) x[i] = (gauss(rnd) * SCHED.initNoiseSigma).toFloat()

        val ts = FloatArray(1)
        val predU = FloatArray(QnnRunner.LATENT)
        val predC = FloatArray(QnnRunner.LATENT)
        val eps = FloatArray(QnnRunner.LATENT)
        val timesteps = SCHED.timesteps(steps)
        val total = timesteps.size * 2
        var done = 0

        for ((idx, t) in timesteps.withIndex()) {
            ts[0] = t.toFloat()
            if (!QnnRunner.runUnet(encU, ts, x, predU)) {
                Log.e(TAG, "UNet(uncond) 失败：${QnnRunner.lastError}")
                return null
            }
            done++
            onProgress?.invoke(done, total)
            if (!QnnRunner.runUnet(encC, ts, x, predC)) {
                Log.e(TAG, "UNet(cond) 失败：${QnnRunner.lastError}")
                return null
            }
            done++
            onProgress?.invoke(done, total)

            for (i in eps.indices) eps[i] = predU[i] + scale * (predC[i] - predU[i])
            ddimStep(x, eps, t, if (idx + 1 < timesteps.size) timesteps[idx + 1] else -1)
        }

        // ③ VAE 解码
        val scaleFactor = 0.18215f
        for (i in x.indices) x[i] /= scaleFactor
        val img = FloatArray(QnnRunner.IMAGE)
        if (!QnnRunner.runVae(x, img)) {
            Log.e(TAG, "VAE 失败：${QnnRunner.lastError}")
            return null
        }

        // ④ [-1,1] → ARGB → PNG
        val w = 512
        val h = 512
        val pixels = IntArray(w * h)
        val plane = w * h
        for (i in 0 until plane) {
            val r = toByte(img[i])
            val g = toByte(img[plane + i])
            val b = toByte(img[2 * plane + i])
            pixels[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }

        // ⑤ 超分（可选）：给 512 的产物补细节，而不是硬拉大 latent。
        //    context 是固定 shape 的，直接在 NPU 上把 512 变 2048 比重新转一套 768/1024 的
        //    UNet context（3.9GB 起、单步翻倍）划算得多，也不会有 SD1.5 在 768 上的构图崩坏。
        val up = if (upscale >= 2 && QnnRunner.hasEsr()) upscale else {
            if (upscale >= 2) Log.w(TAG, "esrgan.bin 未加载，超分跳过，按 512 出图")
            1
        }
        var outW = w
        var outH = h
        var bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        bmp.setPixels(pixels, 0, w, 0, 0, w, h)

        if (up >= 2) {
            val t = SystemClock.elapsedRealtime()
            val rgb = FloatArray(QnnRunner.IMAGE)
            for (i in rgb.indices) rgb[i] = ((img[i] + 1f) * 0.5f).coerceIn(0f, 1f)
            val argb = IntArray(QnnRunner.ESR_PIXELS)
            if (QnnRunner.runEsr(rgb, argb)) {
                val hi = Bitmap.createBitmap(QnnRunner.ESR_SIDE, QnnRunner.ESR_SIDE, Bitmap.Config.ARGB_8888)
                hi.setPixels(argb, 0, QnnRunner.ESR_SIDE, 0, 0, QnnRunner.ESR_SIDE, QnnRunner.ESR_SIDE)
                Log.i(TAG, "超分 x4 完成：${SystemClock.elapsedRealtime() - t} ms")
                // 2 倍请求：从 2048 降到 1024，比直接 2 倍放大更干净（多出来的细节被平均掉一半噪声）
                bmp.recycle()
                bmp = if (up == 2) {
                    Bitmap.createScaledBitmap(hi, 1024, 1024, true).also { hi.recycle() }
                } else {
                    hi
                }
                outW = bmp.width
                outH = bmp.height
            } else {
                Log.w(TAG, "超分失败，退回 512：${QnnRunner.lastError}")
            }
        }

        val out = ByteArrayOutputStream(1 shl 21)
        // ⑥ 画幅比例：超分之后再居中裁切。UNet / ESR 的 shape 都是固定的方形，
        //    改形状要重转 context（3.9GB 起、单步翻倍）；先超分再裁不损失裁切区域的细节。
        val cropped = cropToRatio(bmp, ratio)
        if (cropped !== bmp) {
            bmp.recycle()
            bmp = cropped
            outW = bmp.width
            outH = bmp.height
            Log.i(TAG, "画幅裁切 $ratio → ${outW}×${outH}")
        }
        bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
        Log.i(TAG, "出图 ${outW}×${outH}")
        bmp.recycle()
        return out.toByteArray()
    }

    /** 按 "w:h" 居中裁切；比例非法或已是目标比例时返回原图。 */
    private fun cropToRatio(src: Bitmap, ratio: String): Bitmap {
        val parts = ratio.split(':')
        val rw = parts.getOrNull(0)?.trim()?.toFloatOrNull() ?: return src
        val rh = parts.getOrNull(1)?.trim()?.toFloatOrNull() ?: return src
        if (rw <= 0f || rh <= 0f) return src
        val target = rw / rh
        val current = src.width.toFloat() / src.height
        if (abs(current - target) < 0.01f) return src
        return if (current > target) {
            val w = (src.height * target).toInt().coerceAtMost(src.width)
            val x = (src.width - w) / 2
            Bitmap.createBitmap(src, x, 0, w, src.height)
        } else {
            val h = (src.width / target).toInt().coerceAtMost(src.height)
            val y = (src.height - h) / 2
            Bitmap.createBitmap(src, 0, y, src.width, h)
        }
    }

    private fun toByte(v: Float): Int {
        val x = (v + 1f) * 0.5f
        val c = if (x < 0f) 0f else if (x > 1f) 1f else x
        return (c * 255f + 0.5f).toInt()
    }

    private fun gauss(rnd: java.util.Random): Double {
        // Box–Muller
        val u1 = rnd.nextDouble().coerceAtLeast(1e-12)
        val u2 = rnd.nextDouble()
        return sqrt(-2.0 * ln(u1)) * Math.cos(2.0 * Math.PI * u2)
    }

    private fun ddimStep(x: FloatArray, eps: FloatArray, t: Int, tPrev: Int) {
        val acT = SCHED.alphasCumprod[t]
        // 末步沿用 diffusers 的 final_alpha_cumprod（= alphas_cumprod[0]），保证与参考实现一致
        val acPrev = SCHED.alphasCumprod[if (tPrev < 0) 0 else tPrev]
        val sqrtAcT = sqrt(acT)
        val sqrtOneMinusT = sqrt(1.0 - acT)
        val sqrtPrev = sqrt(acPrev)
        val sqrtOneMinusPrev = sqrt(1.0 - acPrev)
        // **不做 clip_sample**：SD1.5 的 scheduler_config 里 clip_sample=false。
        // 截断 x0 到 [-1,1] 会削掉高光与暗部、让画面发闷（早期版本误开过，
        // 逐元素对比 corr 只有 0.81）。
        for (i in x.indices) {
            val x0 = (x[i] - sqrtOneMinusT * eps[i]) / sqrtAcT
            x[i] = (sqrtPrev * x0 + sqrtOneMinusPrev * eps[i]).toFloat()
        }
    }

    // ---- 释放 ---------------------------------------------------------------

    /**
     * 释放三个 context；[restoreLlama] 为 true 且出图前 LLM 在运行时恢复。
     * 恢复是同步的：agent 下一次请求依赖 LLM 服务已就绪。
     */
    suspend fun release(restoreLlama: Boolean = true) {
        if (state == State.IDLE) return
        QnnRunner.close()
        state = State.IDLE
        if (restoreLlama && llmWasRunning) {
            llmWasRunning = false
            val modelPath = LlamaServerProcess.currentModelPath()
            val port = LlamaServerProcess.currentPort()
            if (modelPath != null && port > 0) {
                Log.i(TAG, "出图完成，恢复 LLM 服务：$modelPath :$port")
                System.gc()
                kotlinx.coroutines.delay(500)
                LlamaServerProcess.start(
                    context, modelPath, port, LlamaServerProcess.activeContextSize,
                )
            } else {
                Log.w(TAG, "无法恢复 LLM：模型路径/端口不可读（model=$modelPath port=$port）")
            }
        }
    }

    /**
     * SD1.5 的噪声调度（scaled_linear beta，1000 步）。
     *
     * 只实现 DDIM（eta=0）——它不需要额外的状态历史，数值稳定，
     * 20 步出图质量与 PNDM 基本一致。
     */
    private object SCHED {
        const val initNoiseSigma = 1.0

        val alphasCumprod: DoubleArray = run {
            val betaStart = 0.00085
            val betaEnd = 0.012
            val n = 1000
            val s = sqrt(betaStart)
            val e = sqrt(betaEnd)
            val ac = DoubleArray(n)
            var prod = 1.0
            for (i in 0 until n) {
                val beta = s + (e - s) * i / (n - 1)
                prod *= 1.0 - beta * beta
                ac[i] = prod
            }
            ac
        }

        /**
         * DDIM 的 leading 间隔 + `steps_offset=1`（SD1.5 的 scheduler_config 就是这个值）。
         *
         * 20 步时：951, 901, … 51, 1。少这个 +1 会整体错位一步（999 起），
         * 与 diffusers 参考实现对不上，画面明显偏灰。
         */
        fun timesteps(steps: Int): IntArray {
            val ratio = 1000 / steps
            return IntArray(steps) { i -> (steps - 1 - i) * ratio + STEPS_OFFSET }
        }

        private const val STEPS_OFFSET = 1
    }
}
