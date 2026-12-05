package cn.yangrq.weixuan.updater

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import cn.yangrq.weixuan.local.GitHubMirror
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * 应用内版本更新：从本项目 GitHub Releases 取最新版并下载安装。
 *
 * 设计口径：
 *  · **只认 `v<major>.<minor>.<patch>` 形式的 tag**。模型权重挂在同一个仓库的另一个
 *    Release（`npu-models-v1`）上，tag 不符合这个正则，天然不会被当成"新版本"。
 *  · 不用 `releases/latest` 接口，而是列一批再自己挑最大值：GitHub 的 "latest" 是
 *    人工标记，删 tag 重建之类操作会让它错位（0.0.7 发版时踩过）。
 *  · APK 下载复用 [cn.yangrq.weixuan.local.AssetDownloads]：同样走镜像测速 + 断点续传，
 *    168MB 在弱网下断一次不至于从头再来。
 */
object AppUpdater {

    const val REPO = "YangRQ-2006/Weixuan"
    const val RELEASES_URL = "https://github.com/$REPO/releases"

    private val TAG_PATTERN = Regex("""^v(\d+)\.(\d+)\.(\d+)$""")

    data class ReleaseInfo(
        /** 纯版本号，如 `0.0.8`。 */
        val version: String,
        val tag: String,
        val notes: String,
        val apkName: String,
        val apkUrl: String,
        val apkBytes: Long,
        val publishedAt: String,
        /** 发版时一并上传的 `<apk>.sha256` 资产；没有则为 null。 */
        val shaUrl: String? = null,
    )

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    /** 已安装版本号；取不到时退回 `0.0.0`（任何发布的版本都算更新）。 */
    fun installedVersion(context: Context): String = runCatching {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName
    }.getOrNull() ?: "0.0.0"

    /** APK 落盘目录（FileProvider 共享给系统安装器）。 */
    fun updateDir(context: Context): File =
        File(context.getExternalFilesDir(null) ?: context.filesDir, "update").apply { mkdirs() }

    /**
     * 查最新版。返回 `null` 表示已经是最新（或没有任何可用的 APK 资产）。
     * 网络/解析异常以 [Result.failure] 返回，由调用方显示原因，不抛到 UI 线程。
     */
    suspend fun check(context: Context): Result<ReleaseInfo?> = withContext(Dispatchers.IO) {
        runCatching {
            val request = Request.Builder()
                .url("https://api.github.com/repos/$REPO/releases?per_page=30")
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", GitHubMirror.USER_AGENT)
                .build()
            val body = client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) error("GitHub API HTTP ${response.code}")
                response.body?.string() ?: error("空响应")
            }
            val array = JSONArray(body)
            val installed = versionParts(installedVersion(context))
            var best: ReleaseInfo? = null
            var bestParts: List<Int>? = null
            for (i in 0 until array.length()) {
                val release = array.optJSONObject(i) ?: continue
                if (release.optBoolean("draft") || release.optBoolean("prerelease")) continue
                val tag = release.optString("tag_name")
                val parts = versionParts(tag.removePrefix("v"))
                if (!TAG_PATTERN.matches(tag)) continue
                val apk = pickApk(release.optJSONArray("assets")) ?: continue
                if (bestParts != null && compareParts(parts, bestParts) <= 0) continue
                best = ReleaseInfo(
                    version = tag.removePrefix("v"),
                    tag = tag,
                    notes = release.optString("body").trim(),
                    apkName = apk.name,
                    apkUrl = apk.url,
                    apkBytes = apk.bytes,
                    publishedAt = release.optString("published_at"),
                    shaUrl = apk.shaUrl,
                )
                bestParts = parts
            }
            val target = best ?: return@runCatching null
            if (compareParts(versionParts(target.version), installed) <= 0) null else target
        }
    }

    private class ApkAsset(val name: String, val url: String, val bytes: Long, val shaUrl: String?)

    /** 在资产里挑 APK：优先 arm64-v8a，其次任意 apk；同名 `.sha256` 一并带出。 */
    private fun pickApk(assets: JSONArray?): ApkAsset? {
        if (assets == null) return null
        val shaByName = mutableMapOf<String, String>()
        for (i in 0 until assets.length()) {
            val asset = assets.optJSONObject(i) ?: continue
            val name = asset.optString("name")
            if (name.endsWith(".sha256", ignoreCase = true)) {
                shaByName[name.removeSuffix(".sha256")] = asset.optString("browser_download_url")
            }
        }
        var fallback: ApkAsset? = null
        for (i in 0 until assets.length()) {
            val asset = assets.optJSONObject(i) ?: continue
            val name = asset.optString("name")
            if (!name.endsWith(".apk", ignoreCase = true)) continue
            val url = asset.optString("browser_download_url")
            if (url.isBlank()) continue
            val hit = ApkAsset(name, url, asset.optLong("size"), shaByName[name])
            if (name.contains("arm64-v8a")) return hit
            if (fallback == null) fallback = hit
        }
        return fallback
    }

    /** 拉 `.sha256` 资产正文（只是一行 64 位十六进制），失败返回空串。 */
    suspend fun fetchSha(url: String): String = withContext(Dispatchers.IO) {
        runCatching {
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", GitHubMirror.USER_AGENT)
                .build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use ""
                response.body?.string().orEmpty()
                    .trim()
                    .split(Regex("\\s+"))
                    .firstOrNull { it.length == 64 }
                    .orEmpty()
            }
        }.getOrDefault("")
    }

    private fun versionParts(version: String): List<Int> {
        val clean = version.trim().removePrefix("v")
        val nums = clean.split('.').map { it.takeWhile(Char::isDigit).toIntOrNull() ?: 0 }
        return listOf(nums.getOrElse(0) { 0 }, nums.getOrElse(1) { 0 }, nums.getOrElse(2) { 0 })
    }

    private fun compareParts(a: List<Int>, b: List<Int>): Int {
        for (i in 0 until maxOf(a.size, b.size)) {
            val diff = (a.getOrElse(i) { 0 }) - (b.getOrElse(i) { 0 })
            if (diff != 0) return diff
        }
        return 0
    }

    /**
     * 拉起系统安装器。
     *
     * 需要 `REQUEST_INSTALL_PACKAGES`；用户关掉「允许安装未知应用」时系统会自己引导，
     * 这里只负责把 FileProvider uri 递过去，不申请该权限的运行时开关。
     */
    fun install(context: Context, apk: File): Result<Unit> = runCatching {
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            apk,
        )
        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
    }

    /** 更新说明里常见 `### 新增功能` 这类标题，原样展示，只做长度收敛。 */
    fun summarizeNotes(notes: String, limit: Int = 1200): String =
        if (notes.length <= limit) notes else notes.take(limit).trimEnd() + "…"
}
