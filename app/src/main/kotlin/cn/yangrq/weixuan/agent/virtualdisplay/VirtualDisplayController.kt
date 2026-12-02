package cn.yangrq.weixuan.agent.virtualdisplay

import android.content.Context
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import cn.yangrq.weixuan.agent.device.BoundedRootCommandExecutor
import cn.yangrq.weixuan.core.AgentLogger
import java.io.File
import org.json.JSONObject

/**
 * 后台虚拟屏（实验特性）。
 *
 * 目的：让 Agent 把目标 App 拉到一个用户看不见的虚拟显示上运行，主屏仍归用户使用。
 * 相比上游 Eta 的实现（LSPosed 注入 system_server + Root app_process 特权桥 + 顶部胶囊装裱），
 * 这里刻意只做「App 进程自建虚拟屏 + Root 命令注入」的最小闭环：
 *
 * - 创建：`DisplayManager.createVirtualDisplay` + 常驻 `ImageReader` 作为屏面，App 自己持有输出 Surface，
 *   因此不需要 MediaProjection 授权，也不需要系统权限；
 * - 启动应用：Root 侧 `am start --display <id>`，把目标 Activity 拉到虚拟屏（是否成功取决于该 App 是否支持多显示）；
 * - 输入：Root 侧 `input --display <id>` 注入点击/滑动/文本；
 * - 观察：从 ImageReader 抓帧落成 PNG，交给已有的 `read_image` 走视觉链路。
 *
 * 已知边界（必须在设备上验证）：
 * 1. 声明了 `resizeableActivity=false` 或 `supportsMultiDisplay=false` 的 App 可能仍然落在主屏，
 *    此时虚拟屏只起到「后台任务宿主」作用，不能保证不抢前台；
 * 2. 部分 ROM 的 `input` 尚未接受 `--display`，代码里带 `-d` 回退；两者都失败会返回 INPUT_FAILED；
 * 3. 虚拟屏常驻会持续合成画面，本身就有功耗成本，用完必须 stop。
 */
internal class VirtualDisplayController(
    private val context: Context,
    private val root: BoundedRootCommandExecutor,
    private val logger: AgentLogger,
) : AutoCloseable {

    private data class Session(
        val displayId: Int,
        val width: Int,
        val height: Int,
        val dpi: Int,
        val display: VirtualDisplay,
        val reader: ImageReader,
        val thread: HandlerThread,
        val startedAtElapsedMs: Long,
    )

    private val lock = Any()
    private var session: Session? = null

    fun isRunning(): Boolean = synchronized(lock) { session != null }

    /** 创建一块后台虚拟屏；重复调用会先释放上一块。 */
    fun start(width: Int = 720, height: Int = 1280, dpi: Int = 320): JSONObject {
        val widthPx = width.coerceIn(400, 1440)
        val heightPx = height.coerceIn(600, 2560)
        val dpiPx = dpi.coerceIn(120, 640)
        synchronized(lock) {
            session?.let { release(it) }
            val thread = HandlerThread("weixuan-virtual-display").also { it.start() }
            val reader = ImageReader.newInstance(widthPx, heightPx, PixelFormat.RGBA_8888, 2)
            val manager = context.getSystemService(DisplayManager::class.java)
                ?: run {
                    reader.close()
                    thread.quitSafely()
                    return errorResult("VIRTUAL_DISPLAY_UNAVAILABLE", "系统没有 DisplayManager 服务")
                }
            val display = manager.createVirtualDisplay(
                "微玄虚拟屏",
                widthPx,
                heightPx,
                dpiPx,
                reader.surface,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC,
                null,
                Handler(thread.looper),
            )
            // VirtualDisplay 本身没有 displayId，真正的编号在它包装的 Display 上。
            val createdId = display?.display?.displayId ?: -1
            if (display == null || createdId <= 0) {
                reader.close()
                thread.quitSafely()
                return errorResult("VIRTUAL_DISPLAY_CREATE_FAILED", "系统拒绝创建虚拟屏")
            }
            session = Session(
                displayId = createdId,
                width = widthPx,
                height = heightPx,
                dpi = dpiPx,
                display = display,
                reader = reader,
                thread = thread,
                startedAtElapsedMs = SystemClock.elapsedRealtime(),
            )
            logger.info(
                "Agent virtual_display action=start outcome=succeeded displayId=$createdId " +
                    "size=${widthPx}x$heightPx dpi=$dpiPx"
            )
            return JSONObject()
                .put("ok", true)
                .put("action", "start")
                .put("display_id", createdId)
                .put("width", widthPx)
                .put("height", heightPx)
                .put("dpi", dpiPx)
                .put(
                    "note",
                    "虚拟屏已就绪。用 action=launch 把目标 App 拉上来，action=observe 抓当前画面，" +
                        "action=tap/swipe/text/key 操作它，用完 action=stop。",
                )
        }
    }

    /** 把目标 App 的启动 Activity 拉到虚拟屏上。 */
    fun launch(packageName: String, component: String = ""): JSONObject = withSession { current ->
        val resolved = if (component.isNotBlank()) {
            component
        } else {
            val target = packageName.trim()
            if (target.isBlank()) return@withSession errorResult("INVALID_ARGUMENT", "需要 package 或 component")
            runCatching {
                context.packageManager.getLaunchIntentForPackage(target)
                    ?.component?.flattenToShortString().orEmpty()
            }.getOrElse { error ->
                return@withSession errorResult("APP_NOT_LAUNCHABLE", error.message ?: "无法解析启动入口")
            }
        }
        if (resolved.isBlank()) {
            return@withSession errorResult("APP_NOT_LAUNCHABLE", "找不到 ${packageName.trim()} 的启动入口")
        }
        val started = root.execute(
            "am start --display ${current.displayId} -n $resolved",
            timeoutMillis = 12_000,
        )
        if (!started.ok) {
            return@withSession errorResult(
                "LAUNCH_FAILED",
                started.stderr.ifBlank { started.stdout }.ifBlank { "am start 退出码 ${started.exitCode}" },
            )
        }
        SystemClock.sleep(600)
        JSONObject()
            .put("ok", true)
            .put("action", "launch")
            .put("display_id", current.displayId)
            .put("component", resolved)
            .put("output", started.stdout.trim().take(400))
            .put(
                "note",
                "若该 App 不支持多显示，画面可能仍落在主屏，请用 action=observe 确认；" +
                    "坐标以虚拟屏像素为准。",
            )
    }

    /** 抓一帧落到 App 缓存目录，返回 PNG 路径；不直接内联图片，交给 read_image 走视觉链路。 */
    fun observe(): JSONObject = withSession { current ->
        val bitmap = runCatching { captureBitmap(current) }.getOrNull()
            ?: return@withSession errorResult(
                "NO_FRAME",
                "虚拟屏暂时没有新画面（App 可能未渲染或已退出）。可先 action=launch 再 observe。",
            )
        val file = File(context.cacheDir, "virtual-display").apply { mkdirs() }
            .resolve("vd-${SystemClock.elapsedRealtime()}.png")
        val written = runCatching {
            file.outputStream().use { out -> bitmap.compress(Bitmap.CompressFormat.PNG, 100, out) }
        }.isSuccess
        bitmap.recycle()
        if (!written) return@withSession errorResult("WRITE_FAILED", "截图写入失败")
        logger.info(
            "Agent virtual_display action=observe outcome=succeeded displayId=${current.displayId} " +
                "bytes=${file.length()}"
        )
        JSONObject()
            .put("ok", true)
            .put("action", "observe")
            .put("display_id", current.displayId)
            .put("width", current.width)
            .put("height", current.height)
            .put("screenshot_path", file.absolutePath)
            .put("screenshot_bytes", file.length())
            .put("note", "需要看画面时用 read_image 读取 screenshot_path；坐标以虚拟屏像素为准。")
    }

    fun tap(x: Int, y: Int): JSONObject = withSession { current ->
        inject(current, "tap ${x.coerceIn(0, current.width - 1)} ${y.coerceIn(0, current.height - 1)}", "tap")
    }

    fun swipe(fromX: Int, fromY: Int, toX: Int, toY: Int, durationMs: Int): JSONObject = withSession { current ->
        val x1 = fromX.coerceIn(0, current.width - 1)
        val y1 = fromY.coerceIn(0, current.height - 1)
        val x2 = toX.coerceIn(0, current.width - 1)
        val y2 = toY.coerceIn(0, current.height - 1)
        inject(current, "swipe $x1 $y1 $x2 $y2 ${durationMs.coerceIn(80, 3_000)}", "swipe")
    }

    fun text(value: String): JSONObject = withSession { current ->
        inject(current, "text ${shellQuote(value.take(MAX_TEXT_CHARS))}", "text")
    }

    fun key(code: String): JSONObject = withSession { current ->
        val normalized = code.trim().ifBlank { return@withSession errorResult("INVALID_ARGUMENT", "key 不能为空") }
        inject(current, "keyevent $normalized", "key")
    }

    /** 释放虚拟屏。 */
    fun stop(): JSONObject = synchronized(lock) {
        val current = session
            ?: return JSONObject().put("ok", true).put("action", "stop").put("running", false)
        release(current)
        session = null
        logger.info("Agent virtual_display action=stop outcome=succeeded displayId=${current.displayId}")
        JSONObject()
            .put("ok", true)
            .put("action", "stop")
            .put("display_id", current.displayId)
            .put("running", false)
    }

    override fun close() {
        synchronized(lock) {
            session?.let { release(it) }
            session = null
        }
    }

    private fun inject(current: Session, command: String, action: String): JSONObject {
        // 多数 Android 12+ 的 input 接受 --display；个别 ROM 只认 -d，失败后回退。
        val primary = root.execute("input --display ${current.displayId} $command", timeoutMillis = 8_000)
        val fallback = if (primary.ok) primary
        else root.execute("input -d ${current.displayId} $command", timeoutMillis = 8_000)
        if (!fallback.ok) {
            return errorResult(
                "INPUT_FAILED",
                "input 注入失败：${fallback.stderr.ifBlank { fallback.stdout }.take(200)}",
            )
        }
        return JSONObject()
            .put("ok", true)
            .put("action", action)
            .put("display_id", current.displayId)
            .put("command", command.take(120))
    }

    private fun captureBitmap(current: Session): Bitmap? {
        val deadline = SystemClock.uptimeMillis() + FRAME_TIMEOUT_MS
        var image: Image? = null
        while (SystemClock.uptimeMillis() < deadline) {
            image = current.reader.acquireLatestImage()
            if (image != null) break
            SystemClock.sleep(20)
        }
        val acquired = image ?: return null
        // android.media.Image 只实现 AutoCloseable，不用 use()，显式 finally 关闭。
        try {
            val plane = acquired.planes[0]
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val rowPadding = rowStride - pixelStride * current.width
            val paddedWidth = current.width + rowPadding / pixelStride
            val padded = Bitmap.createBitmap(paddedWidth, current.height, Bitmap.Config.ARGB_8888)
            padded.copyPixelsFromBuffer(plane.buffer)
            return if (paddedWidth == current.width) {
                padded
            } else {
                Bitmap.createBitmap(padded, 0, 0, current.width, current.height).also { padded.recycle() }
            }
        } finally {
            acquired.close()
        }
    }

    private fun release(current: Session) {
        runCatching { current.display.release() }
        runCatching { current.reader.close() }
        runCatching { current.thread.quitSafely() }
    }

    private inline fun withSession(block: (Session) -> JSONObject): JSONObject {
        val current = synchronized(lock) { session }
            ?: return errorResult("VIRTUAL_DISPLAY_NOT_RUNNING", "虚拟屏未启动，请先 action=start")
        return block(current)
    }

    private fun errorResult(code: String, message: String): JSONObject = JSONObject()
        .put("ok", false)
        .put("code", code)
        .put("error", message)

    private fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    private companion object {
        const val FRAME_TIMEOUT_MS = 800L
        const val MAX_TEXT_CHARS = 400
    }
}
