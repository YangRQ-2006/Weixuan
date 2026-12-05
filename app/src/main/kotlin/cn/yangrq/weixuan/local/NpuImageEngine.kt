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

        val sampler = samplerOf(cfg.sampler)
        val plan = SCHED.plan(steps, sampler)
        Log.i(
            TAG,
            "采样器 $sampler / $steps 步 / cfg ${"%.1f".format(scale)} / " +
                "prompt=\"${cfg.prompt}\" neg=\"${cfg.negativePrompt.orEmpty()}\" seed=$seed",
        )

        // ② 初始噪声：N(0,1) × sqrt(1-ā_999)，SD1.5 的 init_noise_sigma ≈ 1.0
        val rnd = java.util.Random(seed)
        val x = FloatArray(QnnRunner.LATENT)
        for (i in x.indices) x[i] = (gauss(rnd) * SCHED.initNoiseSigma).toFloat()

        val ts = FloatArray(1)
        val predU = FloatArray(QnnRunner.LATENT)
        val predC = FloatArray(QnnRunner.LATENT)
        val eps = FloatArray(QnnRunner.LATENT)
        val x0 = FloatArray(QnnRunner.LATENT)
        val total = plan.steps * 2
        var done = 0

        // DPM++ 2M 的 ddim 状态：上一步的 x0 估计与步长（k-diffusion 的 h）
        var prevX0: FloatArray? = null
        var hPrev = 0.0

        for (idx in 0 until plan.steps) {
            val t = plan.ts[idx]
            ts[0] = t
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

            val sigma = plan.sigma[idx]
            val acT = 1.0 / (1.0 + sigma * sigma)
            val alphaT = sqrt(acT)
            val sqrtOneMinusT = sqrt(1.0 - acT)
            // 数据预测（x0）：DDIM 与 DPM++ 共用
            for (i in x.indices) x0[i] = ((x[i] - sqrtOneMinusT * eps[i]) / alphaT).toFloat()
            // CFG rescale：高 cfg 下 x0 的方差会被放大 → 过饱和/塑料感，
            // 把 x0 的标准差按 0.7 的强度拉回到当前 latent 的水平（ComfyUI 同款做法）。
            if (scale > 3f) rescale(x0, x, 0.7f)

            val sigmaNext = if (idx + 1 < plan.steps) plan.sigma[idx + 1] else 0.0
            if (sampler == Sampler.DDIM) {
                val acPrev = if (sigmaNext <= 0.0) SCHED.alphasCumprod[0] else 1.0 / (1.0 + sigmaNext * sigmaNext)
                val sqrtPrev = sqrt(acPrev)
                val sqrtOneMinusPrev = sqrt(1.0 - acPrev)
                for (i in x.indices) {
                    x[i] = (sqrtPrev * x0[i] + sqrtOneMinusPrev * eps[i]).toFloat()
                }
            } else if (sigmaNext <= 0.0) {
                // 末步：sigma → 0，直接取数据预测
                for (i in x.indices) x[i] = x0[i]
            } else {
                // DPM-Solver++(2M)，k-diffusion 的 sigma 空间实现：
                //   z = x / alpha（把 VP 的 alpha 提出去，等价于 x = x0 + σ·ε）
                //   z_next = (σn/σ)·z + (1 - σn/σ)·D
                // 一阶时 D = x0；二阶时 D = (1 + 1/(2r))·x0 − (1/(2r))·x0_prev，r = h_prev/h
                val alphaNext = 1.0 / sqrt(1.0 + sigmaNext * sigmaNext)
                val ratio = sigmaNext / sigma
                val h = ln(sigma / sigmaNext)
                val prev = prevX0
                if (prev == null) {
                    for (i in x.indices) {
                        val z = x[i] / alphaT
                        x[i] = (alphaNext * (ratio * z + (1.0 - ratio) * x0[i])).toFloat()
                    }
                } else {
                    val r = hPrev / h
                    val c = 1.0 / (2.0 * r)
                    for (i in x.indices) {
                        val z = x[i] / alphaT
                        val d = (1.0 + c) * x0[i] - c * prev[i]
                        x[i] = (alphaNext * (ratio * z + (1.0 - ratio) * d)).toFloat()
                    }
                }
                if (prevX0 == null) prevX0 = FloatArray(x0.size)
                System.arraycopy(x0, 0, prevX0, 0, x0.size)
                hPrev = h
            }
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
                // 与双三次按 85:15 混合：Real-ESRGAN 会把纹理「洗」得很均匀，
                // 纯 GAN 输出放大看有塑料感；掺入一点原始插值能保住边缘的自然过渡。
                blendWithBicubic(hi, bmp)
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

    /**
     * 超分结果与双三次放大结果按 85:15 混合（原地写入 [hi]）。
     *
     * Real-ESRGAN 对生成图会输出非常「干净」的纹理，放大后偏塑料；掺一点双三次
     * 可以保留原始边缘的轻微模糊，观感更接近照片而不是渲染图。
     */
    private fun blendWithBicubic(hi: Bitmap, src: Bitmap) {
        val side = QnnRunner.ESR_SIDE
        val base = Bitmap.createScaledBitmap(src, side, side, true)
        val a = IntArray(QnnRunner.ESR_PIXELS)
        val b = IntArray(QnnRunner.ESR_PIXELS)
        hi.getPixels(a, 0, side, 0, 0, side, side)
        base.getPixels(b, 0, side, 0, 0, side, side)
        base.recycle()
        // 定点数混合：0.85 / 0.15 → 217 / 38（和 255，避免逐像素浮点）
        for (i in a.indices) {
            val x = a[i]
            val y = b[i]
            val r = (((x shr 16) and 0xFF) * 217 + ((y shr 16) and 0xFF) * 38) shr 8
            val g = (((x shr 8) and 0xFF) * 217 + ((y shr 8) and 0xFF) * 38) shr 8
            val bl = ((x and 0xFF) * 217 + (y and 0xFF) * 38) shr 8
            a[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or bl
        }
        hi.setPixels(a, 0, side, 0, 0, side, side)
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

    /**
     * CFG rescale：把数据预测的方差拉回 latent 的水平。
     *
     * 高 cfg 时 `eps_u + s(eps_c - eps_u)` 会把 x0 推出训练分布，表现为颜色过饱和、
     * 皮肤发塑料光。按 [amount] 的强度把 x0 的标准差插值到 x 的标准差即可压回。
     */
    private fun rescale(x0: FloatArray, x: FloatArray, amount: Float) {
        var m0 = 0.0
        var m1 = 0.0
        for (v in x0) m0 += v.toDouble() * v
        for (v in x) m1 += v.toDouble() * v
        val s0 = sqrt(m0 / x0.size)
        val s1 = sqrt(m1 / x.size)
        if (s0 < 1e-6 || s1 < 1e-6) return
        val f = ((1f - amount) + amount * (s1 / s0)).toFloat()
        for (i in x0.indices) x0[i] *= f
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

    /** 采样器：DDIM 保留用于 A/B 与复现旧图；默认 DPM++ 2M。 */
    enum class Sampler { DDIM, DPMPP_2M }

    private fun samplerOf(name: String?): Sampler =
        if (name?.lowercase()?.contains("ddim") == true) Sampler.DDIM else Sampler.DPMPP_2M

    /** 采样计划：模型输入的时间步 + 与之对应的连续 sigma。 */
    private class Plan(val ts: FloatArray, val sigma: DoubleArray) {
        val steps: Int get() = ts.size
    }

    /**
     * SD1.5 的噪声调度（scaled_linear beta，1000 步）。
     *
     * DDIM 与 DPM++ 共用同一张 alphas_cumprod 表：sigma = sqrt((1-ā)/ā)、alpha = sqrt(ā)，
     * 两者在 VP 参数化下完全等价，只是时间步取法不同。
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

        /** t 处的 sigma（t = 0 最干净，999 最噪） */
        fun sigmaAt(t: Int): Double {
            val ac = alphasCumprod[t.coerceIn(0, 999)]
            return sqrt((1.0 - ac) / ac)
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

        fun plan(steps: Int, sampler: Sampler): Plan {
            if (sampler == Sampler.DDIM) {
                val t = timesteps(steps)
                return Plan(
                    FloatArray(t.size) { t[it].toFloat() },
                    DoubleArray(t.size) { sigmaAt(t[it]) },
                )
            }
            return karrasPlan(steps)
        }

        /**
         * Karras 噪声表：σ_i = (σmax^(1/ρ) + i/(n-1)·(σmin^(1/ρ) − σmax^(1/ρ)))^ρ，ρ=7。
         *
         * 与线性间隔相比，它在低噪段（细节成形）放更多步、高噪段少放，是 SD1.5 上
         * DPM++ 的推荐搭配。sigma 是连续量，时间步用 alphas_cumprod 反查并线性插值，
         * 保证模型看到的噪声水平与积分器一致。
         */
        private fun karrasPlan(steps: Int): Plan {
            val rho = 7.0
            val sMax = sigmaAt(999)
            val sMin = sigmaAt(0)
            val a = Math.pow(sMax, 1.0 / rho)
            val b = Math.pow(sMin, 1.0 / rho)
            val ts = FloatArray(steps)
            val sig = DoubleArray(steps)
            for (i in 0 until steps) {
                val s = Math.pow(a + (b - a) * i / (steps - 1), rho)
                sig[i] = s
                ts[i] = tForSigma(s)
            }
            return Plan(ts, sig)
        }

        /** sigma → 连续时间步：ac = 1/(1+σ²)，在 alphas_cumprod 上反查并线性插值。 */
        private fun tForSigma(sigma: Double): Float {
            val ac = 1.0 / (1.0 + sigma * sigma)
            var lo = 0
            var hi = 999
            while (lo < hi) {
                val mid = (lo + hi) / 2
                if (alphasCumprod[mid] > ac) lo = mid + 1 else hi = mid
            }
            val i1 = lo.coerceIn(0, 999)
            val i0 = (i1 - 1).coerceAtLeast(0)
            val a0 = alphasCumprod[i0]
            val a1 = alphasCumprod[i1]
            if (i1 == i0 || a0 == a1) return i1.toFloat()
            val u = ((ac - a0) / (a1 - a0)).coerceIn(0.0, 1.0)
            return (i0 + u).toFloat()
        }
    }
}
