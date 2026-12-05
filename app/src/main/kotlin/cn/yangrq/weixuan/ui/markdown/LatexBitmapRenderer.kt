package cn.yangrq.weixuan.ui.markdown

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.util.LruCache
import android.view.View
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import kotlin.coroutines.resume

/**
 * 用内置 KaTeX 把 LaTeX 公式离屏渲染成 Bitmap。
 *
 * 为什么不是 WebView 直接进列表：聊天里的公式可能几十条，每条一个 WebView 的常驻内存
 * 是几十 MB 级别；这里只保留**一个**离屏 WebView 串行复用，产物按
 * (公式, 字号, 颜色, 宽度) 缓存成 Bitmap，滚动时只做图片绘制。
 *
 * 许可说明：KaTeX 为 MIT，资源随 APK 打包在 `assets/katex/`，不依赖网络。
 * 不采用 jlatexmath-android（GPLv2），因为它会与本项目的 PolyForm Noncommercial 冲突。
 */
internal object LatexBitmapRenderer {

    private val mutex = Mutex()
    private val cache = object : LruCache<String, Bitmap>(32) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount / 1024
    }
    private var webView: WebView? = null

    suspend fun render(
        context: Context,
        latex: String,
        textSizePx: Int,
        textColor: Int,
        maxWidthPx: Int,
        displayMode: Boolean = true,
    ): Bitmap? = withContext(Dispatchers.Main.immediate) {
        val key = "$displayMode|$textSizePx|$textColor|$maxWidthPx|$latex"
        cache.get(key)?.let { return@withContext it }
        mutex.withLock {
            cache.get(key)?.let { return@withLock it }
            val view = obtain(context)
            try {
                val bitmap = draw(view, latex, textSizePx, textColor, maxWidthPx, displayMode)
                bitmap?.let { cache.put(key, it) }
                bitmap
            } catch (_: Throwable) {
                null
            }
        }
    }

    fun clear() {
        cache.evictAll()
        webView?.destroy()
        webView = null
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun obtain(context: Context): WebView {
        webView?.let { return it }
        return WebView(context.applicationContext).apply {
            settings.javaScriptEnabled = true
            settings.allowFileAccess = true
            settings.blockNetworkLoads = true
            setBackgroundColor(Color.TRANSPARENT)
            // 软件层保证未 attach 到窗口时 draw 仍有内容（硬件层依赖合成器）。
            setLayerType(View.LAYER_TYPE_SOFTWARE, null)
        }.also { webView = it }
    }

    private suspend fun draw(
        view: WebView,
        latex: String,
        textSizePx: Int,
        textColor: Int,
        maxWidthPx: Int,
        displayMode: Boolean,
    ): Bitmap {
        loadAndAwait(view, html(latex, textSizePx, textColor, maxWidthPx, displayMode))
        // WebView 的排版与字形上传在 onPageFinished 后还会晚一两帧，稍等再量。
        delay(48)
        val unspecified = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        view.measure(unspecified, unspecified)
        var width = view.measuredWidth.coerceIn(1, maxWidthPx)
        var height = view.measuredHeight.coerceAtLeast(1)
        if (view.measuredWidth > maxWidthPx) {
            view.measure(
                View.MeasureSpec.makeMeasureSpec(maxWidthPx, View.MeasureSpec.EXACTLY),
                unspecified,
            )
            width = maxWidthPx
            height = maxOf(height, view.measuredHeight)
        }
        height = height.coerceAtMost(MAX_HEIGHT_PX)
        view.layout(0, 0, width, height)
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(bitmap))
        return bitmap
    }

    private suspend fun loadAndAwait(view: WebView, data: String) =
        suspendCancellableCoroutine<Unit> { continuation ->
            var resumed = false
            view.webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    if (!resumed) {
                        resumed = true
                        continuation.resume(Unit)
                    }
                }
            }
            view.loadDataWithBaseURL(ASSET_BASE, data, "text/html", "UTF-8", null)
            continuation.invokeOnCancellation { view.stopLoading() }
        }

    private fun html(
        latex: String,
        sizePx: Int,
        color: Int,
        maxWidth: Int,
        displayMode: Boolean,
    ): String {
        val rgba = "rgba(${Color.red(color)},${Color.green(color)},${Color.blue(color)}," +
            "${Color.alpha(color) / 255f})"
        val script = JSONObject.quote(latex)
        return """
            <!doctype html><html><head><meta charset="utf-8">
            <link rel="stylesheet" href="katex.min.css">
            <style>
              html,body{margin:0;padding:0;background:transparent;overflow:hidden;}
              body{width:${maxWidth}px;}
              #m{display:inline-block;color:$rgba;font-size:${sizePx}px;line-height:1.35;}
            </style></head>
            <body><div id="m"></div>
            <script src="katex.min.js"></script>
            <script>
              try {
                katex.render($script, document.getElementById('m'), {
                  displayMode: $displayMode,
                  throwOnError: false,
                  strict: false
                });
              } catch (error) {}
            </script></body></html>
        """.trimIndent()
    }

    private const val ASSET_BASE = "file:///android_asset/katex/"
    private const val MAX_HEIGHT_PX = 3_000
}
