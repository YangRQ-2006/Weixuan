package cn.yangrq.weixuan.local

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/**
 * GitHub 下载加速镜像。
 *
 * 为什么需要：模型权重放在 GitHub Release 上（免费、无限期、单文件 2GB 够用），
 * 但国内直连 `release-assets.githubusercontent.com` 经常只有几十 KB/s 甚至超时。
 * 这些公共反代把 `https://github.com/<owner>/<repo>/releases/download/...` 原样拼在前缀后面即可，
 * 支持 Range，能配合断点续传。
 *
 * 镜像的可用性随墙随时变化，所以**不写死首选**：每次下载前对每个源做一次
 * 「256KB 小样本 + 首字节延迟」探测，按实测速率排序，失败的一律排在后面兜底。
 * 探测结果缓存 10 分钟，避免同一批四个文件重复测速。
 */
data class MirrorSource(
    /** 展示名，出现在下载进度里，便于判断当前走的是哪个源。 */
    val label: String,
    /** 反代前缀；直连 GitHub 用空串。 */
    val prefix: String,
) {
    fun wrap(url: String): String = if (prefix.isEmpty()) url else prefix + url
}

/** 单次测速结果。 */
data class MirrorProbe(
    val source: MirrorSource,
    val ok: Boolean,
    /** 首字节延迟（ms）。 */
    val latencyMs: Long,
    /** 实测速率（KB/s）。 */
    val speedKbps: Long,
    val error: String? = null,
) {
    /** 速率优先、延迟次之的排序分；失败为 -1。 */
    val score: Long
        get() = if (!ok) -1 else speedKbps * 10_000 / latencyMs.coerceAtLeast(50)
}

object GitHubMirror {

    /**
     * 源列表（2026-12-05 实测，国内宽带）：
     *  ghfast 0.9MB/s、gh-proxy 0.38MB/s、ghproxy.net 0.15MB/s，均支持 Range（206）；
     *  llkk / moeyy / gitmirror 已挂，不再列出——留着只会让探测多等 8 秒。
     * 真实顺序由每次下载前的测速决定，这里只是候选集。
     */
    val SOURCES: List<MirrorSource> = listOf(
        MirrorSource("ghfast", "https://ghfast.top/"),
        MirrorSource("gh-proxy", "https://gh-proxy.com/"),
        MirrorSource("ghproxy.net", "https://ghproxy.net/"),
        MirrorSource("GitHub 直连", ""),
    )

    private const val PROBE_BYTES = 262_144L
    private const val CACHE_MS = 10 * 60 * 1000L

    private val client = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private val cache = mutableMapOf<String, Pair<Long, List<MirrorProbe>>>()

    /** 按实测速率排序的镜像列表；[force] 为 true 时忽略缓存（下载失败重试时用）。 */
    suspend fun rank(url: String, force: Boolean = false): List<MirrorProbe> {
        synchronized(cache) {
            cache[url]?.let { (at, hits) ->
                if (!force && System.currentTimeMillis() - at < CACHE_MS) return hits
            }
        }
        val hits = withContext(Dispatchers.IO) {
            coroutineScope {
                SOURCES.map { source -> async { probe(source, url) } }.awaitAll()
            }
        }
        val ranked = hits.sortedWith(
            compareByDescending<MirrorProbe> { it.ok }.thenByDescending { it.score },
        )
        synchronized(cache) { cache[url] = System.currentTimeMillis() to ranked }
        return ranked
    }

    /**
     * 单个源测速：拉文件头 256KB。
     *
     * 用 Range 而不是 HEAD，是因为多数反代对 HEAD 直接 405 或返回错误的 Content-Length，
     * 只有真的读到字节才知道这条链路通不通。
     */
    private fun probe(source: MirrorSource, url: String): MirrorProbe {
        val started = System.currentTimeMillis()
        var firstByteAt = 0L
        return try {
            val request = Request.Builder()
                .url(source.wrap(url))
                .header("Range", "bytes=0-${PROBE_BYTES - 1}")
                .header("User-Agent", USER_AGENT)
                .build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    return MirrorProbe(
                        source, false, 0, 0,
                        "HTTP ${response.code}",
                    )
                }
                val body = response.body ?: return MirrorProbe(source, false, 0, 0, "空响应")
                val buffer = ByteArray(16 * 1024)
                var read = 0L
                while (read < PROBE_BYTES) {
                    val n = body.byteStream().read(buffer)
                    if (n <= 0) break
                    if (firstByteAt == 0L) firstByteAt = System.currentTimeMillis() - started
                    read += n
                }
                val elapsed = (System.currentTimeMillis() - started).coerceAtLeast(1)
                if (read <= 0) return MirrorProbe(source, false, elapsed, 0, "无数据")
                val kbps = read * 1000 / elapsed / 1024
                MirrorProbe(
                    source = source,
                    ok = true,
                    latencyMs = if (firstByteAt > 0) firstByteAt else elapsed,
                    speedKbps = kbps,
                )
            }
        } catch (e: Exception) {
            MirrorProbe(source, false, System.currentTimeMillis() - started, 0, e.shortMessage())
        }
    }

    internal const val USER_AGENT = "WeiXuan-Android"
}

internal fun Throwable.shortMessage(): String =
    message?.takeIf { it.isNotBlank() } ?: this::class.java.simpleName
