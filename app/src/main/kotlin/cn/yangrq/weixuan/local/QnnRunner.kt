package cn.yangrq.weixuan.local

/**
 * QNN HTP 引擎的 JNI 桥（libweixuan_qnn.so → qnn_core）。
 *
 * 一个 handle 同时持有 TE / UNet / VAE 三个 context（合计约 2.1GB），
 * 加载一次后常驻，出图时只传小张量，避免重复反序列化 1.7GB 的 UNet context。
 *
 * 模型文件命名固定：`unet.bin` / `text_encoder.bin` / `vae.bin`
 * （由 qairt-context-binary-generator 生成，图名 unet_f16p / te2_16 / vae16）。
 *
 * 非线程安全：所有调用必须在同一个线程上串行执行。
 */
object QnnRunner {

    const val TE_IDS = 77
    const val ENC_DIM = 77 * 768
    const val LATENT = 4 * 64 * 64
    const val IMAGE = 3 * 512 * 512

    /** 超分（Real-ESRGAN x4）输出边长与像素数 */
    const val ESR_SIDE = 2048
    const val ESR_PIXELS = ESR_SIDE * ESR_SIDE

    @Volatile
    private var loaded = false

    private external fun nativeCreate(libDir: String, adspDir: String, modelDir: String): Long
    private external fun nativeDestroy(handle: Long)
    private external fun nativeRunTe(handle: Long, ids: IntArray, out: FloatArray): Boolean
    private external fun nativeRunUnet(
        handle: Long, enc: FloatArray, ts: FloatArray,
        sample: FloatArray, out: FloatArray,
    ): Boolean
    private external fun nativeRunVae(handle: Long, latent: FloatArray, out: FloatArray): Boolean
    private external fun nativeHasEsr(handle: Long): Boolean
    private external fun nativeRunEsr(handle: Long, image: FloatArray, outArgb: IntArray): Boolean
    private external fun nativeLastError(): String

    private var handle = 0L

    /** 最近一次失败原因（中文可直接展示） */
    @Volatile
    var lastError: String = ""
        private set

    fun ensureLibrary() {
        if (!loaded) {
            System.loadLibrary("weixuan_qnn")
            loaded = true
        }
    }

    val isOpen: Boolean get() = handle != 0L

    /**
     * 打开后端并加载三个 context。
     * @param libDir nativeLibraryDir（libQnnHtp.so / libQnnSystem.so / skel 所在）
     * @param adspDir 额外 ADSP 搜索目录（放 libqnnhtpv81.cat）
     * @param modelDir 含 unet.bin / text_encoder.bin / vae.bin
     */
    fun open(libDir: String, adspDir: String, modelDir: String): Boolean {
        ensureLibrary()
        if (handle != 0L) return true
        val h = nativeCreate(libDir, adspDir, modelDir)
        if (h == 0L) {
            lastError = nativeLastError()
            return false
        }
        handle = h
        return true
    }

    fun close() {
        if (handle != 0L) {
            nativeDestroy(handle)
            handle = 0L
        }
    }

    fun runTe(ids: IntArray, out: FloatArray): Boolean =
        guard { nativeRunTe(handle, ids, out) }

    fun runUnet(enc: FloatArray, ts: FloatArray, sample: FloatArray, out: FloatArray): Boolean =
        guard { nativeRunUnet(handle, enc, ts, sample, out) }

    fun runVae(latent: FloatArray, out: FloatArray): Boolean =
        guard { nativeRunVae(handle, latent, out) }

    /** 超分图是否已随引擎加载（`esrgan.bin` 存在且加载成功）。 */
    fun hasEsr(): Boolean = handle != 0L && nativeHasEsr(handle)

    /** 512×512 的 [0,1] RGB 平面 → 2048×2048 的 ARGB 像素。 */
    fun runEsr(image: FloatArray, outArgb: IntArray): Boolean =
        guard { nativeRunEsr(handle, image, outArgb) }

    private inline fun guard(block: () -> Boolean): Boolean {
        if (handle == 0L) {
            lastError = "引擎未加载"
            return false
        }
        val ok = block()
        if (!ok) lastError = nativeLastError()
        return ok
    }
}
